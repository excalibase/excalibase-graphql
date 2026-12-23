package io.github.excalibase.overload;

import io.github.excalibase.http.RequestThreads;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ProjectShareTest {

    private static final String BUSY = "proj-busy";
    private static final String OTHER = "proj-other";

    private static int fill(ProjectShare share, String project) {
        int admitted = 0;
        while (admitted < 10_000 && share.tryAcquire(project)) {
            admitted++;
        }
        return admitted;
    }

    @Test
    @DisplayName("one busy project alone gets its share of the capacity and no more")
    void aloneStopsAtTheShare() {
        assertThat(fill(new ProjectShare(512, 75), BUSY)).isEqualTo(384);
    }

    @Test
    @DisplayName("a second project is admitted although the first is over its share")
    void aCalmProjectIsAdmittedBesideABusyOne() {
        ProjectShare share = new ProjectShare(512, 75);
        fill(share, BUSY);

        assertThat(share.tryAcquire(OTHER)).isTrue();
    }

    @Test
    @DisplayName("several busy projects shrink together and still leave capacity free")
    void severalBusyProjectsLeaveHeadroom() {
        ProjectShare share = new ProjectShare(512, 75);
        int total = 0;
        for (int round = 0; round < 20; round++) {
            for (int project = 0; project < 4; project++) {
                total += fill(share, "proj-" + project);
            }
        }

        assertThat(total).isLessThan(512);
        assertThat(share.tryAcquire(OTHER)).isTrue();
    }

    @Test
    @DisplayName("a finished request gives the project its place back")
    void releaseFreesThePlace() {
        ProjectShare share = new ProjectShare(4, 75);
        fill(share, BUSY);

        share.release(BUSY);

        assertThat(share.tryAcquire(BUSY)).isTrue();
        assertThat(share.tryAcquire(BUSY)).isFalse();
    }

    @Test
    @DisplayName("a request that may not be refused is still counted")
    void acquireCountsWithoutRefusing() {
        ProjectShare share = new ProjectShare(4, 75);
        fill(share, BUSY);

        share.acquire(BUSY);
        share.release(BUSY);

        assertThat(share.tryAcquire(BUSY)).isFalse();
        assertThat(share.inFlight()).isEqualTo(3);
    }

    @Test
    @DisplayName("a share of 100 percent refuses nothing")
    void fullShareIsUnlimited() {
        ProjectShare share = new ProjectShare(2, 100);

        for (int i = 0; i < 10; i++) {
            assertThat(share.tryAcquire(BUSY)).isTrue();
        }
    }

    @Test
    @DisplayName("even the smallest capacity admits a project's first request")
    void smallestCapacityAdmitsOne() {
        assertThat(new ProjectShare(1, 1).tryAcquire(BUSY)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 101})
    @DisplayName("a share outside 1 to 100 percent stops start-up")
    void shareOutOfRangeIsRefused(int percent) {
        assertThatThrownBy(() -> new ProjectShare(10, percent))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("app.overload.max-project-share-percent");
    }

    @Test
    @DisplayName("a single-project engine refuses nothing, however much of the bound its project holds")
    void singleProjectEngineIsUnlimited() {
        ProjectShare share = new OverloadConfig().projectShare(new ConnectionBound(8, 8, 8, 8, 8),
                new RequestThreads(null, null), 75, "");

        for (int i = 0; i < 100; i++) {
            assertThat(share.tryAcquire("only")).isTrue();
        }
    }
}
