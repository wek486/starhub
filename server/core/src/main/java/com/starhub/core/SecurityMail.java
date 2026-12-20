package com.starhub.core;

import jakarta.mail.*;
import jakarta.mail.internet.*;
import java.nio.charset.StandardCharsets;
import java.util.Properties;
import java.util.concurrent.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE;

/**
 * V0.24 account mail (verification codes and sign-in alerts) over plain SMTP. Not configured means the
 * email features answer 503 and everything else keeps working. Addresses and codes are never logged.
 */
@Component
class SecurityMail {
    private static final Logger log = LoggerFactory.getLogger(SecurityMail.class);
    private final String host, user, password, from;
    private final int port;
    private final boolean ssl;
    private final ExecutorService background = new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(200), r -> { Thread t = new Thread(r, "account-mail"); t.setDaemon(true); return t; },
            new ThreadPoolExecutor.DiscardPolicy());

    SecurityMail(@Value("${STARHUB_MAIL_HOST:}") String host, @Value("${STARHUB_MAIL_PORT:465}") int port,
                 @Value("${STARHUB_MAIL_USER:}") String user, @Value("${STARHUB_MAIL_PASSWORD:}") String password,
                 @Value("${STARHUB_MAIL_FROM:}") String from, @Value("${STARHUB_MAIL_SSL:true}") boolean ssl) {
        this.host = host;
        this.port = port;
        this.user = user;
        this.password = password;
        this.from = from.isBlank() ? user : from;
        this.ssl = ssl;
    }

    boolean configured() { return !host.isBlank() && !from.isBlank(); }

    static ResponseStatusException unavailable() {
        return new ResponseStatusException(SERVICE_UNAVAILABLE, "邮件服务未开通，请稍后再试或联系管理员");
    }

    /** Sends now; 503 when mail is not configured or the server refuses. */
    void send(String to, String subject, String text) {
        if (!configured()) throw unavailable();
        try {
            deliver(to, subject, text);
        } catch (MessagingException | RuntimeException failed) {
            log.warn("account mail not sent: {}", failed.getClass().getSimpleName());
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "邮件发送失败，请稍后重试");
        }
    }

    /** Best effort, off the request thread (sign-in alerts). Silently skipped when not configured. */
    void sendLater(String to, String subject, String text) {
        if (!configured()) return;
        background.execute(() -> {
            try { deliver(to, subject, text); }
            catch (MessagingException | RuntimeException failed) {
                log.warn("account alert mail not sent: {}", failed.getClass().getSimpleName());
            }
        });
    }

    protected void deliver(String to, String subject, String text) throws MessagingException {
        Properties p = new Properties();
        String proto = ssl ? "smtps" : "smtp";
        p.put("mail.transport.protocol", proto);
        p.put("mail." + proto + ".host", host);
        p.put("mail." + proto + ".port", Integer.toString(port));
        p.put("mail." + proto + ".auth", Boolean.toString(!user.isBlank()));
        p.put("mail." + proto + ".connectiontimeout", "5000");
        p.put("mail." + proto + ".timeout", "8000");
        p.put("mail." + proto + ".writetimeout", "8000");
        if (!ssl) p.put("mail.smtp.starttls.required", "true");
        Session session = Session.getInstance(p);
        MimeMessage message = new MimeMessage(session);
        try {
            message.setFrom(new InternetAddress(from, "星集 StarHub", StandardCharsets.UTF_8.name()));
        } catch (java.io.UnsupportedEncodingException impossible) {
            message.setFrom(new InternetAddress(from));
        }
        message.setRecipient(Message.RecipientType.TO, new InternetAddress(to, true));
        message.setSubject(subject, StandardCharsets.UTF_8.name());
        message.setText(text, StandardCharsets.UTF_8.name());
        try (Transport transport = session.getTransport(proto)) {
            transport.connect(host, port, user.isBlank() ? null : user, password.isBlank() ? null : password);
            transport.sendMessage(message, message.getAllRecipients());
        }
    }
}
