package com.starhub.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** Test classpath only. Appends each account mail to <dir>/<address>.txt so the integration test can read codes. */
@Component
@Primary
@Profile("mail-fixture")
class MailFixture extends SecurityMail {
    private final Path dir;

    MailFixture(@Value("${starhub.mail.fixture-dir}") String dir) {
        super("fixture.invalid", 465, "", "", "noreply@fixture.invalid", true);
        this.dir = Path.of(dir);
    }

    @Override protected synchronized void deliver(String to, String subject, String text) {
        try {
            Files.createDirectories(dir);
            Files.writeString(dir.resolve(to + ".txt"), "SUBJECT " + subject + "\n" + text + "\n----\n",
                    StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
