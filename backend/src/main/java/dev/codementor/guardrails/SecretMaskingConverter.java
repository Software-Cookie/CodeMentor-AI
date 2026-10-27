package dev.codementor.guardrails;

import ch.qos.logback.classic.pattern.MessageConverter;
import ch.qos.logback.classic.spi.ILoggingEvent;

// Logback converter used as %maskedMsg in logback-spring.xml: every log message passes through the secret redactor,
// so API keys, JWTs, bearer tokens or private keys never reach log files even if a developer logs them by mistake.
public class SecretMaskingConverter extends MessageConverter {

    // Formats the message as usual, then redacts secrets.
    @Override
    public String convert(ILoggingEvent event) {
        return PiiRedactor.redactSecrets(super.convert(event));
    }
}
