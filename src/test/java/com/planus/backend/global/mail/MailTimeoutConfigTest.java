package com.planus.backend.global.mail;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.mail.MailSenderAutoConfiguration;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.mail.MailException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSenderImpl;

/**
 * SMTP 타임아웃 설정 (#188). JavaMail 기본값은 무제한이라 SMTP 서버가 멈추면 메일 스레드가 영원히 묶인다.
 * application.yaml 의 타임아웃과 application-dev.yml 의 SMTP 설정이 함께 적용되는지, 멈춘 서버에 시간 안에 실패하는지 본다.
 */
class MailTimeoutConfigTest {

    private ServerSocket silentServer;
    private final List<Socket> accepted = new ArrayList<>();

    @BeforeEach
    void startSilentServer() throws IOException {
        // 연결은 받지만 SMTP 인사말을 영원히 보내지 않는 서버
        silentServer = new ServerSocket(0);
        Thread t = new Thread(() -> {
            try {
                while (!silentServer.isClosed()) {
                    accepted.add(silentServer.accept());
                }
            } catch (IOException ignored) {
                // 종료
            }
        });
        t.setDaemon(true);
        t.start();
    }

    @AfterEach
    void stop() throws IOException {
        silentServer.close();
        for (Socket s : accepted) {
            s.close();
        }
    }

    private ApplicationContextRunner runnerWithDevConfig() {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(MailSenderAutoConfiguration.class))
                .withPropertyValues(
                        "MAIL_USERNAME=u",
                        "MAIL_PASSWORD=p",
                        "spring.mail.host=127.0.0.1",
                        "spring.mail.port=" + silentServer.getLocalPort())
                .withInitializer(ctx -> {
                    try {
                        YamlPropertySourceLoader loader = new YamlPropertySourceLoader();
                        for (String f : new String[] {"application.yaml", "application-dev.yml"}) {
                            for (PropertySource<?> ps : loader.load(f, new ClassPathResource(f))) {
                                ctx.getEnvironment().getPropertySources().addLast(ps);
                            }
                        }
                    } catch (IOException e) {
                        throw new IllegalStateException(e);
                    }
                });
    }

    @Test
    @DisplayName("공통 타임아웃과 dev 의 SMTP 설정이 함께 적용된다")
    void timeoutsAndDevSmtpPropertiesAreMerged() {
        runnerWithDevConfig().run(ctx -> {
            JavaMailSenderImpl sender = ctx.getBean(JavaMailSenderImpl.class);
            assertThat(sender.getJavaMailProperties())
                    .containsEntry("mail.smtp.connectiontimeout", "5000")
                    .containsEntry("mail.smtp.timeout", "5000")
                    .containsEntry("mail.smtp.writetimeout", "5000")
                    .containsEntry("mail.smtp.starttls.enable", "true");
        });
    }

    @Test
    @DisplayName("SMTP 서버가 응답하지 않으면 무한정 기다리지 않고 타임아웃(5초) 안팎에 실패한다")
    void silentServer_failsWithinTimeout() {
        runnerWithDevConfig().run(ctx -> {
            JavaMailSenderImpl sender = ctx.getBean(JavaMailSenderImpl.class);
            SimpleMailMessage message = new SimpleMailMessage();
            message.setTo("user@example.com");
            message.setText("t");

            long start = System.nanoTime();
            assertThatThrownBy(() -> sender.send(message)).isInstanceOf(MailException.class);
            long elapsedMs = (System.nanoTime() - start) / 1_000_000;
            assertThat(elapsedMs).isBetween(4_000L, 9_000L);
        });
    }
}
