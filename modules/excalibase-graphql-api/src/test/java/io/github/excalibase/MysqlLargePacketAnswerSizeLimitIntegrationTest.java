package io.github.excalibase;

import org.testcontainers.containers.MySQLContainer;

/**
 * The same limit against a server whose packet limit is above the engine's, the MySQL default: the driver refuses the
 * answer itself and drops the connection.
 */
class MysqlLargePacketAnswerSizeLimitIntegrationTest extends MysqlAnswerSizeLimitIntegrationTest {

    static final MySQLContainer<?> LARGE_PACKETS = new MySQLContainer<>("mysql:8.4")
            .withCommand("--max-allowed-packet=64M");

    @Override
    MySQLContainer<?> server() {
        return LARGE_PACKETS;
    }
}
