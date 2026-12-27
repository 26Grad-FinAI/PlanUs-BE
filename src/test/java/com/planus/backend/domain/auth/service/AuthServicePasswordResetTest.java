package com.planus.backend.domain.auth.service;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.planus.backend.domain.auth.dto.PasswordResetSendRequest;
import com.planus.backend.domain.auth.repository.PasswordResetCodeRepository;
import com.planus.backend.domain.user.entity.AuthProvider;
import com.planus.backend.domain.user.entity.UserAccount;
import com.planus.backend.domain.user.repository.UserAccountRepository;
import com.planus.backend.global.mail.MailService;
import com.planus.backend.global.security.JwtProvider;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 비밀번호 재설정 메일은 커밋 뒤 메일 전용 스레드로 넘긴다 (#188). */
class AuthServicePasswordResetTest {

    private static final String EMAIL = "user@example.com";

    private UserAccountRepository userAccountRepository;
    private PasswordResetCodeRepository passwordResetCodeRepository;
    private MailService mailService;
    private AuthService authService;

    @BeforeEach
    void setUp() {
        userAccountRepository = mock(UserAccountRepository.class);
        passwordResetCodeRepository = mock(PasswordResetCodeRepository.class);
        mailService = mock(MailService.class);
        authService = new AuthService(
                userAccountRepository,
                passwordResetCodeRepository,
                mock(PasswordEncoder.class),
                mock(JwtProvider.class),
                mock(jakarta.persistence.EntityManager.class),
                mailService);
        when(userAccountRepository.findByEmail(EMAIL))
                .thenReturn(Optional.of(UserAccount.builder()
                        .id(1L)
                        .email(EMAIL)
                        .provider(AuthProvider.LOCAL)
                        .build()));
        TransactionSynchronizationManager.initSynchronization();
    }

    @AfterEach
    void tearDown() {
        TransactionSynchronizationManager.clearSynchronization();
    }

    @Test
    @DisplayName("메일은 요청 스레드에서 보내지 않고, 트랜잭션 커밋 뒤에 비동기 발송으로 넘긴다")
    void sendPasswordResetCode_submitsAsyncMailAfterCommit() {
        authService.sendPasswordResetCode(new PasswordResetSendRequest(EMAIL));

        verify(passwordResetCodeRepository).save(any());
        verify(mailService, never()).sendVerificationCodeAsync(anyString(), anyString());
        verify(mailService, never()).sendVerificationCode(anyString(), anyString());

        TransactionSynchronizationManager.getSynchronizations().forEach(TransactionSynchronization::afterCommit);

        verify(mailService).sendVerificationCodeAsync(eq(EMAIL), anyString());
        verify(mailService, never()).sendVerificationCode(anyString(), anyString());
    }

    @Test
    @DisplayName("메일 풀이 가득 차 제출이 거부돼도 요청은 실패하지 않는다")
    void sendPasswordResetCode_rejectedSubmission_doesNotFail() {
        doThrow(new TaskRejectedException("full"))
                .when(mailService)
                .sendVerificationCodeAsync(anyString(), anyString());

        authService.sendPasswordResetCode(new PasswordResetSendRequest(EMAIL));
        TransactionSynchronizationManager.getSynchronizations().forEach(TransactionSynchronization::afterCommit);

        verify(mailService).sendVerificationCodeAsync(eq(EMAIL), anyString());
    }

    @Test
    @DisplayName("가입되지 않은 이메일이면 코드를 만들지 않고 메일도 보내지 않는다")
    void sendPasswordResetCode_unknownEmail_noMail() {
        authService.sendPasswordResetCode(new PasswordResetSendRequest("none@example.com"));
        TransactionSynchronizationManager.getSynchronizations().forEach(TransactionSynchronization::afterCommit);

        verify(passwordResetCodeRepository, never()).save(any());
        verify(mailService, never()).sendVerificationCodeAsync(anyString(), anyString());
    }
}
