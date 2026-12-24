package ctu.core.logger;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

/**
 * Lightweight logger with configurable log levels.
 *
 * Logging is OFF by default. Enable with JVM args:
 *
 * -Dctu.log.level=DEBUG
 *
 * Log levels (from lowest to highest): TRACE, DEBUG, INFO, WARN, ERROR, OFF
 *
 * @author Fentus
 */
public class Log {
	public enum Level {
		TRACE(0), DEBUG(1), INFO(2), WARN(3), ERROR(4), OFF(5);

		private final int value;

		Level(int value) {
			this.value = value;
		}

		public int getValue() {
			return value;
		}
	}

	private static Object logger;
	private static Method traceMethod;
	private static Method debugMethod;
	private static Method infoMethod;
	private static Method warnMethod;
	private static Method errorMethod;

	private static final Level LOG_LEVEL;
	private static final boolean LOGGING_ENABLED;

	static {
		String levelStr = System.getProperty("ctu.log.level", "OFF").toUpperCase();
		Level parsedLevel;

		try {
			parsedLevel = Level.valueOf(levelStr);
		} catch (IllegalArgumentException e) {
			parsedLevel = Level.OFF;
		}

		LOG_LEVEL = parsedLevel;
		LOGGING_ENABLED = LOG_LEVEL != Level.OFF;

		if (LOGGING_ENABLED) {
			try {
				Class<?> loggerFactoryClass = Class.forName("org.slf4j.LoggerFactory");
				Method getLoggerMethod = loggerFactoryClass.getMethod("getLogger", String.class);
				// A literal name, not Log.class.getName(): the logback rule
				// <logger name="ctu.core.logger.Log"> must keep matching even when the
				// client is built with -H:AdvancedObfuscation, which renames the class.
				logger = getLoggerMethod.invoke(null, "ctu.core.logger.Log");

				traceMethod = logger.getClass().getMethod("trace", String.class);
				debugMethod = logger.getClass().getMethod("debug", String.class);
				infoMethod = logger.getClass().getMethod("info", String.class);
				warnMethod = logger.getClass().getMethod("warn", String.class);
				errorMethod = logger.getClass().getMethod("error", String.class);
			} catch (ClassNotFoundException | NoSuchMethodException | IllegalAccessException | InvocationTargetException e) {
				logger = null;
			}
		} else {
			logger = null;
		}
	}

	public static Level getLevel() {
		return LOG_LEVEL;
	}

	/**
	 * Cheap check to avoid building expensive log-message strings when the level is gated off.
	 * Use as: {@code if (Log.isTraceEnabled()) Log.trace("..." + expensive + "...");}
	 */
	public static boolean isTraceEnabled() {
		return LOG_LEVEL.getValue() <= Level.TRACE.getValue();
	}

	public static boolean isDebugEnabled() {
		return LOG_LEVEL.getValue() <= Level.DEBUG.getValue();
	}

	public static void trace(String message) {
		log(Level.TRACE, traceMethod, message);
	}

	public static void debug(String message) {
		log(Level.DEBUG, debugMethod, message);
	}

	public static void info(String message) {
		log(Level.INFO, infoMethod, message);
	}

	public static void warn(String message) {
		log(Level.WARN, warnMethod, message);
	}

	public static void error(String message) {
		log(Level.ERROR, errorMethod, message);
	}

	public static void error(String message, Throwable throwable) {
		error(message);
		trace(Level.ERROR, errorMethod, throwable);
	}

	public static void warn(String message, Throwable throwable) {
		warn(message);
		trace(Level.WARN, warnMethod, throwable);
	}

	public static void debug(String message, Throwable throwable) {
		debug(message);
		trace(Level.DEBUG, debugMethod, throwable);
	}

	private static void trace(Level level, Method method, Throwable throwable) {
		if (throwable != null && enabled(level, method)) {
			write(method, stackTrace(throwable));
		}
	}

	/** The stack trace, every line of it indented: a line that starts at the margin is always a message. */
	static String stackTrace(Throwable throwable) {
		java.io.StringWriter sw = new java.io.StringWriter();
		throwable.printStackTrace(new java.io.PrintWriter(sw));
		StringBuilder out = new StringBuilder();
		for (String line : sw.toString().split("\\R")) {
			out.append(line.startsWith("\t") ? "" : "\t").append(oneLine(line)).append('\n');
		}
		return out.toString();
	}

	/** {@code message} on one line: its line breaks and other control characters are written out, tabs stay. */
	public static String oneLine(String message) {
		if (message == null) {
			return null;
		}
		StringBuilder out = null;
		for (int i = 0; i < message.length(); i++) {
			char c = message.charAt(i);
			boolean breaks = c != '\t' && Character.isISOControl(c) || c == '\u2028' || c == '\u2029';
			if (breaks && out == null) {
				out = new StringBuilder(message.length() + 16).append(message, 0, i);
			}
			if (out == null) {
				continue;
			}
			if (!breaks) {
				out.append(c);
			} else if (c == '\n') {
				out.append("\\n");
			} else if (c == '\r') {
				out.append("\\r");
			} else {
				out.append(String.format("\\u%04x", (int) c));
			}
		}
		return out != null ? out.toString() : message;
	}

	private static boolean enabled(Level level, Method method) {
		return LOGGING_ENABLED && logger != null && method != null && level.getValue() >= LOG_LEVEL.getValue();
	}

	private static void log(Level level, Method method, String message) {
		if (enabled(level, method)) {
			write(method, oneLine(message));
		}
	}

	private static void write(Method method, String message) {
		try {
			method.invoke(logger, message);
		} catch (IllegalAccessException | InvocationTargetException e) {
			// ignore
		}
	}
}
