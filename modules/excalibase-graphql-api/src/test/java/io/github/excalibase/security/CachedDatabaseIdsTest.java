package io.github.excalibase.security;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A db- id is turned into the internal key by the platform; every other id is left exactly as it came. */
class CachedDatabaseIdsTest {

    private static final String ALIAS = "db-abc";
    private static final String KEY = "proj-abc";
    private static final String CLIENT = "10.0.0.1";
    private static final Duration HIT_TTL = Duration.ofSeconds(30);
    private static final Duration MISS_TTL = Duration.ofSeconds(2);

    private final long[] nowMillis = {1_000L};
    private final List<String> asked = new ArrayList<>();
    private final Map<String, String> platform = new HashMap<>(Map.of(ALIAS, KEY));
    private boolean platformDown;

    private CachedDatabaseIds.Lookup lookup() {
        return alias -> {
            asked.add(alias);
            if (platformDown) {
                throw new DatabaseIdLookupException("platform unreachable", null);
            }
            return Optional.ofNullable(platform.get(alias));
        };
    }

    private CachedDatabaseIds ids(int lookupsPerSecond) {
        return new CachedDatabaseIds(lookup(), LookupLimiter.perSecond(lookupsPerSecond), null,
                HIT_TTL, MISS_TTL, 100, () -> nowMillis[0]);
    }

    @ParameterizedTest
    @ValueSource(strings = {"proj-abc", "proj_x", "legacy", "db", "db-"})
    @DisplayName("an id that is not a db- id is returned as it is, with no platform call")
    void otherIdsPassThrough(String id) {
        assertThat(ids(50).keyOf(id, CLIENT)).isEqualTo(id);
        assertThat(asked).isEmpty();
    }

    @Test
    @DisplayName("a db- id becomes the internal key and the answer is held until its time is up")
    void resolvesAndCaches() {
        CachedDatabaseIds ids = ids(50);

        assertThat(ids.keyOf(ALIAS, CLIENT)).isEqualTo(KEY);
        assertThat(ids.keyOf(ALIAS, CLIENT)).isEqualTo(KEY);
        assertThat(asked).containsExactly(ALIAS);

        nowMillis[0] += HIT_TTL.toMillis();
        assertThat(ids.keyOf(ALIAS, CLIENT)).isEqualTo(KEY);
        assertThat(asked).containsExactly(ALIAS, ALIAS);
    }

    @Test
    @DisplayName("a db- id the platform does not know is unknown, remembered briefly, then asked again")
    void unknownIsRememberedBriefly() {
        CachedDatabaseIds ids = ids(50);

        assertThatThrownBy(() -> ids.keyOf("db-nope", CLIENT)).isInstanceOf(UnknownProjectException.class);
        assertThatThrownBy(() -> ids.keyOf("db-nope", CLIENT)).isInstanceOf(UnknownProjectException.class);
        assertThat(asked).containsExactly("db-nope");

        platform.put("db-nope", "proj-nope");
        nowMillis[0] += MISS_TTL.toMillis();
        assertThat(ids.keyOf("db-nope", CLIENT)).isEqualTo("proj-nope");
    }

    @Test
    @DisplayName("an unknown db- id never makes the proj- id of the same suffix unknown, nor the reverse")
    void aliasAndKeyDoNotShareEntries() {
        CachedDatabaseIds ids = ids(50);
        assertThatThrownBy(() -> ids.keyOf("db-zzz", CLIENT)).isInstanceOf(UnknownProjectException.class);

        assertThat(ids.keyOf("proj-zzz", CLIENT)).isEqualTo("proj-zzz");
        assertThat(ids.keyOf(ALIAS, CLIENT)).isEqualTo(KEY);
        assertThat(ids.keyOf(KEY, CLIENT)).isEqualTo(KEY);
    }

    @Test
    @DisplayName("a failed lookup is an error, never cached and never a guess")
    void failureIsNotCached() {
        CachedDatabaseIds ids = ids(50);
        platformDown = true;

        assertThatThrownBy(() -> ids.keyOf(ALIAS, CLIENT)).isInstanceOf(DatabaseIdLookupException.class);
        assertThatThrownBy(() -> ids.keyOf(ALIAS, CLIENT)).isInstanceOf(DatabaseIdLookupException.class);
        assertThat(asked).hasSize(2);

        platformDown = false;
        assertThat(ids.keyOf(ALIAS, CLIENT)).isEqualTo(KEY);
    }

    @Test
    @DisplayName("lookups past the allowance are throttled without a platform call; held answers are not")
    void throttlesLookupsButNotHeldAnswers() {
        CachedDatabaseIds ids = ids(1);
        ids.keyOf(ALIAS, CLIENT);

        for (int i = 0; i < 10; i++) {
            ids.keyOf(ALIAS, CLIENT);
        }
        assertThat(asked).hasSize(1);

        int refused = 0;
        for (int i = 0; i < 10; i++) {
            try {
                ids.keyOf("db-other" + i, CLIENT);
            } catch (ProjectLookupThrottledException _) {
                refused++;
            } catch (UnknownProjectException _) {
                // inside the burst the platform is asked
            }
        }
        assertThat(refused).isPositive();
    }

    @ParameterizedTest
    @ValueSource(strings = {"db-other", "../x", "a/b", ""})
    @DisplayName("an answer that is another db- id or not the shape of a key is refused, not followed")
    void refusesAnAnswerThatIsNotAKey(String answer) {
        platform.put(ALIAS, answer);
        CachedDatabaseIds ids = ids(50);

        assertThatThrownBy(() -> ids.keyOf(ALIAS, CLIENT)).isInstanceOf(DatabaseIdLookupException.class);
    }

    @Test
    @DisplayName("a database whose key is its own db- id resolves to itself")
    void keyThatIsItsOwnAlias() {
        platform.put(ALIAS, ALIAS);

        assertThat(ids(50).keyOf(ALIAS, CLIENT)).isEqualTo(ALIAS);
    }

    @Test
    @DisplayName("held answers are bounded: the oldest goes first")
    void boundedHeldAnswers() {
        CachedDatabaseIds ids = new CachedDatabaseIds(lookup(), LookupLimiter.perSecond(50), null,
                HIT_TTL, MISS_TTL, 2, () -> nowMillis[0]);
        platform.put("db-a", "proj-a");
        platform.put("db-b", "proj-b");
        platform.put("db-c", "proj-c");

        ids.keyOf("db-a", CLIENT);
        ids.keyOf("db-b", CLIENT);
        ids.keyOf("db-c", CLIENT);
        ids.keyOf("db-a", CLIENT);

        assertThat(asked).containsExactly("db-a", "db-b", "db-c", "db-a");
    }

    @Test
    @DisplayName("the off switch returns every id as it came")
    void offReturnsIdsUnchanged() {
        assertThat(DatabaseIds.off().keyOf(ALIAS, CLIENT)).isEqualTo(ALIAS);
    }

    @ParameterizedTest
    @ValueSource(strings = {"db-x#", "db-x{", "db-x%3Fy", "db-x\"y", "db-x/y", "db-x y"})
    @DisplayName("an id that cannot be a project id is unknown, with no platform call")
    void malformedIdsAreUnknownWithoutALookup(String id) {
        CachedDatabaseIds ids = ids(50);

        assertThatThrownBy(() -> ids.keyOf(id, CLIENT)).isInstanceOf(UnknownProjectException.class);
        assertThat(asked).isEmpty();
    }

    @Test
    @DisplayName("an id over 64 characters is unknown, with no platform call")
    void overlongIdIsUnknownWithoutALookup() {
        CachedDatabaseIds ids = ids(50);
        String tooLong = "db-" + "a".repeat(70);

        assertThatThrownBy(() -> ids.keyOf(tooLong, CLIENT)).isInstanceOf(UnknownProjectException.class);
        assertThat(asked).isEmpty();
    }

    @Test
    @DisplayName("evictAll forgets held answers and remembered unknowns")
    void evictAllForgetsEverything() {
        CachedDatabaseIds ids = ids(50);
        ids.keyOf(ALIAS, CLIENT);
        assertThatThrownBy(() -> ids.keyOf("db-nope", CLIENT)).isInstanceOf(UnknownProjectException.class);
        platform.put("db-nope", "proj-nope");

        ids.evictAll();

        assertThat(ids.keyOf(ALIAS, CLIENT)).isEqualTo(KEY);
        assertThat(ids.keyOf("db-nope", CLIENT)).isEqualTo("proj-nope");
        assertThat(asked).containsExactly(ALIAS, "db-nope", ALIAS, "db-nope");
    }

    @Test
    @DisplayName("the switch off has nothing to evict")
    void offEvictsNothing() {
        assertThatCode(() -> DatabaseIds.off().evictAll()).doesNotThrowAnyException();
    }
}
