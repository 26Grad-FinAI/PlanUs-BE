package com.planus.backend.global.mail;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.mail.MailException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

/** 이메일 발송 서비스. */
@Slf4j
@Service
@RequiredArgsConstructor
public class MailService {

    private final JavaMailSender mailSender;

    /** 비밀번호 재설정 인증코드를 이메일로 발송한다. */
    public void sendVerificationCode(String email, String code) {
        SimpleMailMessage message = new SimpleMailMessage();
        message.setTo(email);
        message.setSubject("[Planus] 비밀번호 재설정 인증코드");
        message.setText("비밀번호 재설정 인증코드: " + code + "\n\n이 코드는 10분간 유효합니다.");
        mailSender.send(message);
    }

    /**
     * {@link #sendVerificationCode}를 메일 전용 스레드에서 실행한다 (#188). 실패는 로그만 남긴다:
     * 요청은 이미 응답했고, 사용자는 코드를 다시 요청할 수 있다.
     */
    @Async("mailExecutor")
    public void sendVerificationCodeAsync(String email, String code) {
        try {
            sendVerificationCode(email, code);
        } catch (MailException e) {
            log.warn("비밀번호 재설정 메일 발송 실패: {}", e.getMessage());
        }
    }
}
