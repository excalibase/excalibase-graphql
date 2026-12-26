package io.github.excalibase.support;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.JdbcDatabaseContainer;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

/** Direct access to a test database, for arranging and checking rows behind the engine's back. */
public final class DatabaseAccess {

    private DatabaseAccess() {
    }

    public static JdbcTemplate template(JdbcDatabaseContainer<?> database) {
        return new JdbcTemplate(new DriverManagerDataSource(database.getJdbcUrl(), database.getUsername(),
                database.getPassword()));
    }

    /**
     * Connections on which preparing a statement runs {@code write} and then throws an {@link Error}, as a
     * request that runs out of memory half way does.
     */
    public static DataSource writingThenFailing(DataSource pool, String write) {
        return new DelegatingDataSource(pool) {
            @Override
            public Connection getConnection() throws SQLException {
                Connection real = super.getConnection();
                return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                        new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                            if ("prepareStatement".equals(method.getName())) {
                                try (Statement statement = real.createStatement()) {
                                    statement.executeUpdate(write);
                                }
                                throw new StackOverflowError("thrown by the test");
                            }
                            try {
                                return method.invoke(real, args);
                            } catch (InvocationTargetException e) {
                                throw e.getCause();
                            }
                        });
            }
        };
    }
}
