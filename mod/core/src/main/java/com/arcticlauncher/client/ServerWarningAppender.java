package com.arcticlauncher.client;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;

/** Observes Minecraft's Log4j warnings. Stack capture runs on the watchdog daemon. */
final class ServerWarningAppender extends AbstractAppender {
    @SuppressWarnings("deprecation") // Constructor shared by Minecraft's oldest and newest Log4j versions.
    private ServerWarningAppender() {
        super("Arctic server watchdog", null, null); // i18n-ignore: appender name
    }

    static void install() {
        try {
            org.apache.logging.log4j.Logger root = LogManager.getRootLogger();
            if (root instanceof Logger) {
                ServerWarningAppender appender = new ServerWarningAppender();
                appender.start();
                ((Logger) root).addAppender(appender);
            }
        } catch (LinkageError | RuntimeException unavailable) {
            // Tick timing still works if a mod replaced the logging backend.
        }
    }

    @Override
    public void append(LogEvent event) {
        if (event.getLevel().intLevel() <= Level.WARN.intLevel() && event.getMessage() != null) {
            ServerTickWatchdog.warn(event.getMessage().getFormattedMessage());
        }
    }
}
