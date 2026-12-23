package io.github.excalibase;

import io.github.excalibase.metadata.ValidateCommand;
import io.github.excalibase.observability.StartupSettings;
import io.micronaut.context.ApplicationContext;
import io.micronaut.runtime.Micronaut;
import io.micronaut.runtime.server.EmbeddedServer;
import java.time.Duration;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class ExcalibaseGraphqlApplication {

    private static final Logger log = LoggerFactory.getLogger(ExcalibaseGraphqlApplication.class);

    public static void main(String[] args) {
        if (args.length > 0 && ValidateCommand.COMMAND.equals(args[0])) {
            System.exit(ValidateCommand.run(args, System.getenv(), System.out, System.err));
        }
        NativeImageDefaults.apply(System.getProperties());
        Map<String, Object> settings = StartupSettings.from(System.getenv());
        StartupSettings.applyLoggerLevels(settings);
        ApplicationContext context = Micronaut.build(args)
                .mainClass(ExcalibaseGraphqlApplication.class)
                .banner(false)
                .properties(settings)
                .build();
        serve(context);
    }

    /**
     * Starts the engine and stops it by closing the context. The hook {@code Micronaut.run} registers stops the
     * server first, which cuts every connection before the graceful stop begins, so WebSockets ended with 1006
     * instead of 1012 (EXC-1197). Closing the context runs the graceful stop first.
     */
    private static void serve(ApplicationContext context) {
        try {
            long started = System.nanoTime();
            context.start();
            EmbeddedServer server = context.getBean(EmbeddedServer.class).start();
            stopOnShutdown(context);
            log.info("Startup completed in {}ms. Server Running: {}",
                    Duration.ofNanos(System.nanoTime() - started).toMillis(), server.getURL());
        } catch (Throwable failure) {
            // Errors too, as the framework's own start did: an engine that could not start must exit.
            log.error("Error starting the engine", failure);
            System.exit(1);
        }
    }

    private static void stopOnShutdown(ApplicationContext context) {
        try {
            Runtime.getRuntime().addShutdownHook(new Thread(context::stop, "engine-stop"));
        } catch (IllegalStateException stopping) {
            // the stop arrived during start-up: no hook can be added any more
            log.info("Stopped while starting", stopping);
            context.stop();
        }
    }
}
