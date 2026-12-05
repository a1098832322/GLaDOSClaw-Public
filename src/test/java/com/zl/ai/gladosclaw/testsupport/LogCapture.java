package com.zl.ai.gladosclaw.testsupport;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.stream.Collectors;

/**
 * 日志断言夹具：把某个 SLF4J logger 的事件抓进内存，供测试检查"日志里到底写了什么"。
 *
 * <p>用于验证 provider 层不再把请求体、凭据与用户内容写进日志。项目此前没有这类
 * 夹具（没有测试断言过日志内容），因此抽成可复用的测试支持类。</p>
 *
 * <p>用法：{@code try (LogCapture capture = LogCapture.attach("gladosclaw.provider")) { ... }}，
 * 关闭时自动摘除 appender 并还原级别。</p>
 */
public final class LogCapture implements AutoCloseable {

    private final Logger logger;
    private final Level previousLevel;
    private final ListAppender<ILoggingEvent> appender;

    private LogCapture(Logger logger, Level previousLevel, ListAppender<ILoggingEvent> appender) {
        this.logger = logger;
        this.previousLevel = previousLevel;
        this.appender = appender;
    }

    /**
     * 挂载到指定 logger 名（如 {@code gladosclaw.provider}），并把级别降到 TRACE
     * 以便连 DEBUG 日志一起断言。
     */
    public static LogCapture attach(String loggerName) {
        Logger logger = (Logger) LoggerFactory.getLogger(loggerName);
        Level previous = logger.getLevel();
        logger.setLevel(Level.TRACE);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        return new LogCapture(logger, previous, appender);
    }

    /** 所有已捕获事件拼成的文本（含格式化后的消息与字段）。 */
    public String text() {
        return events().stream()
                .map(ILoggingEvent::getFormattedMessage)
                .collect(Collectors.joining("\n"));
    }

    public List<ILoggingEvent> events() {
        return List.copyOf(appender.list);
    }

    /** 消息以 {@code message} 开头的事件，便于按具体日志行定位。 */
    public List<ILoggingEvent> eventsWithMessage(String message) {
        return appender.list.stream()
                .filter(event -> event.getFormattedMessage() != null
                        && event.getFormattedMessage().startsWith(message))
                .toList();
    }

    public void clear() {
        appender.list.clear();
    }

    @Override
    public void close() {
        logger.detachAppender(appender);
        appender.stop();
        logger.setLevel(previousLevel);
    }
}
