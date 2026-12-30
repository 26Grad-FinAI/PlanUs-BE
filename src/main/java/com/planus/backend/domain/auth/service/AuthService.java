package com.planus.backend.domain.auth.service;

import com.planus.backend.domain.auth.converter.AuthConverter;
import com.planus.backend.domain.auth.dto.LoginRequest;
import com.planus.backend.domain.auth.dto.LoginResponse;
import com.planus.backend.domain.auth.dto.PasswordResetRequest;
import com.planus.backend.domain.auth.dto.PasswordResetSendRequest;
import com.planus.backend.domain.auth.dto.PasswordResetVerifyRequest;
import com.planus.backend.domain.auth.dto.ReissueRequest;
import com.planus.backend.domain.auth.dto.SignUpRequest;
import com.planus.backend.domain.auth.dto.SignUpResponse;
import com.planus.backend.domain.auth.entity.PasswordResetCode;
import com.planus.backend.domain.auth.repository.PasswordResetCodeRepository;
import com.planus.backend.domain.user.entity.AuthProvider;
import com.planus.backend.domain.user.entity.UserAccount;
import com.planus.backend.domain.user.repository.UserAccountRepository;
import com.planus.backend.global.apiPayload.code.GeneralErrorCode;
import com.planus.backend.global.apiPayload.exception.GeneralException;
import com.planus.backend.global.mail.MailService;
import com.planus.backend.global.security.JwtProvider;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 인증 비즈니스 로직. 회원가입·로그인 처리 및 JWT 발급을 담당한다. */
@Slf4j
@Service
@RequiredArgsConstructor
public class AuthService {

    private static final Pattern EMAIL_PATTERN = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");
    private static final Pattern PASSWORD_PATTERN = Pattern.compile("^(?=.*[A-Za-z])(?=.*\\d).{8,}$");

    /** 타이밍 공격 방지용 더미 BCrypt 해시. 이메일 미존재 시 비교에만 사용하며 실제 로그인에 쓰이지 않는다. */
    private static final String DUMMY_PASSWORD_HASH = "$2a$10$N9qo8uLOickgx2ZMRZoMyeIjZAgcfl7p92ldGxad68LJZdL17lhWy";

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int RESET_CODE_EXPIRY_MINUTES = 10;

    private final UserAccountRepository userAccountRepository;
    private final PasswordResetCodeRepository passwordResetCodeRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtProvider jwtProvider;
    private final EntityManager entityManager;
    private final MailService mailService;

    /**
     * 회원가입을 처리한다.
     *
     * <p>약관 동의 → 이메일 형식 → 이메일 중복 → 비밀번호 강도 → 비밀번호 일치 순으로 검증하며,
     * 검증 통과 후 BCrypt 암호화된 비밀번호로 사용자를 저장하고 JWT 토큰을 발급한다.</p>
     *
     * @param request 회원가입 요청 DTO
     * @return 가입된 사용자 정보 및 JWT 토큰
     */
    @Transactional
    public SignUpResponse signUp(SignUpRequest request) {
        validateTerms(request.agreeToTerms());
        validateEmailFormat(request.email());
        validateEmailDuplicate(request.email());
        validatePasswordStrength(request.password());
        validatePasswordMatch(request.password(), request.confirmPassword());

        UserAccount user = AuthConverter.toUserAccount(request, passwordEncoder.encode(request.password()));
        UserAccount savedUser = userAccountRepository.save(user);

        String accessToken = jwtProvider.generateAccessToken(savedUser.getId());
        String refreshToken = jwtProvider.generateRefreshToken(savedUser.getId());
        savedUser.updateRefreshToken(jwtProvider.hashToken(refreshToken));

        return AuthConverter.toSignUpResponse(savedUser, accessToken, refreshToken);
    }

    /**
     * 이메일/비밀번호로 로그인을 처리한다.
     *
     * <p>이메일로 사용자를 조회하고 BCrypt 비밀번호를 검증한 뒤 JWT 토큰을 발급한다.
     * 소셜 로그인 사용자가 이메일/비밀번호로 로그인 시도 시 SOCIAL_LOGIN_EMAIL_CONFLICT를 반환한다.
     * 이메일 미존재 시에도 더미 해시로 BCrypt 비교를 수행해 응답 시간을 균일하게 유지하며,
     * 이메일 미존재와 비밀번호 불일치를 동일한 에러코드로 처리해 타이밍 공격과 계정 열거 공격을 방지한다.</p>
     *
     * @param request 이메일, 비밀번호
     * @return 사용자 정보 및 JWT 토큰
     */
    @Transactional
    public LoginResponse login(LoginRequest request) {
        Optional<UserAccount> foundUser = userAccountRepository.findByEmail(request.email());

        if (foundUser.isPresent() && foundUser.get().getProvider() != AuthProvider.LOCAL) {
            throw new GeneralException(GeneralErrorCode.SOCIAL_LOGIN_EMAIL_CONFLICT);
        }

        String encodedPassword = foundUser.map(UserAccount::getPassword).orElse(DUMMY_PASSWORD_HASH);
        boolean passwordMatches = passwordEncoder.matches(request.password(), encodedPassword);

        if (foundUser.isEmpty() || !passwordMatches) {
            throw new GeneralException(GeneralErrorCode.INVALID_CREDENTIALS);
        }

        UserAccount user = foundUser.get();
        String accessToken = jwtProvider.generateAccessToken(user.getId());
        String refreshToken = jwtProvider.generateRefreshToken(user.getId());
        user.updateRefreshToken(jwtProvider.hashToken(refreshToken));

        return AuthConverter.toLoginResponse(user, accessToken, refreshToken);
    }

    /**
     * 리프레시 토큰을 검증하고 새 액세스/리프레시 토큰을 발급한다(Refresh Token Rotation).
     *
     * <p>제출된 토큰의 서명·만료를 검증한 뒤, SHA-256 해시를 DB 저장값과 비교한다.
     * 검증 통과 시 새 토큰을 발급하고 DB의 해시를 갱신하여 이전 토큰을 무효화한다.</p>
     *
     * @param request 리프레시 토큰
     * @return 새 액세스/리프레시 토큰 및 사용자 정보
     * @throws GeneralException 만료된 토큰이면 EXPIRED_TOKEN, 불일치·변조면 INVALID_TOKEN
     */
    @Transactional
    public LoginResponse reissue(ReissueRequest request) {
        Long userId = jwtProvider.parseUserId(request.refreshToken());

        UserAccount user = Optional.ofNullable(
                        entityManager.find(UserAccount.class, userId, LockModeType.PESSIMISTIC_WRITE))
                .orElseThrow(() -> new GeneralException(GeneralErrorCode.INVALID_TOKEN));

        String incomingHash = jwtProvider.hashToken(request.refreshToken());
        if (!incomingHash.equals(user.getRefreshToken())) {
            throw new GeneralException(GeneralErrorCode.INVALID_TOKEN);
        }

        String newAccessToken = jwtProvider.generateAccessToken(userId);
        String newRefreshToken = jwtProvider.generateRefreshToken(userId);
        user.updateRefreshToken(jwtProvider.hashToken(newRefreshToken));

        return AuthConverter.toLoginResponse(user, newAccessToken, newRefreshToken);
    }

    /**
     * 로그아웃을 처리한다.
     *
     * <p>DB에 저장된 리프레시 토큰 해시를 null로 갱신하여 이후 토큰 재발급을 불가능하게 만든다.</p>
     *
     * @param userId 로그아웃할 사용자 ID (SecurityContext에서 추출)
     */
    @Transactional
    public void logout(Long userId) {
        UserAccount user = userAccountRepository
                .findById(userId)
                .orElseThrow(() -> new GeneralException(GeneralErrorCode.NOT_FOUND));
        user.updateRefreshToken(null);
    }

    /**
     * 회원 탈퇴를 처리한다.
     *
     * <p>사용자 계정을 DB에서 삭제한다.</p>
     *
     * @param userId 탈퇴할 사용자 ID (SecurityContext에서 추출)
     */
    @Transactional
    public void withdraw(Long userId) {
        UserAccount user = userAccountRepository
                .findById(userId)
                .orElseThrow(() -> new GeneralException(GeneralErrorCode.NOT_FOUND));
        userAccountRepository.delete(user);
    }

    /**
     * 비밀번호 재설정 인증코드를 생성하고 이메일로 발송한다.
     *
     * @param request 이메일 주소
     */
    @Transactional
    public void sendPasswordResetCode(PasswordResetSendRequest request) {
        Optional<UserAccount> foundUser = userAccountRepository.findByEmail(request.email());

        if (foundUser.isEmpty() || foundUser.get().getProvider() != AuthProvider.LOCAL) {
            return;
        }

        passwordResetCodeRepository.deleteByEmail(request.email());

        String code = String.format("%06d", RANDOM.nextInt(1_000_000));
        PasswordResetCode resetCode = PasswordResetCode.builder()
                .email(request.email())
                .code(code)
                .expiresAt(LocalDateTime.now().plusMinutes(RESET_CODE_EXPIRY_MINUTES))
                .build();
        passwordResetCodeRepository.save(resetCode);

        // 메일은 커밋 뒤 메일 전용 스레드에서 보낸다 (#188). 요청 스레드에서 SMTP 를 기다리면, 트랜잭션 밖이라도
        // open-in-view 의 EntityManager 가 요청 끝까지 쥐는 DB 커넥션과 Tomcat 스레드를 SMTP 응답까지 붙잡는다.
        String email = request.email();
        runAfterCommit(() -> submitResetMail(email, code));
    }

    private void submitResetMail(String email, String code) {
        try {
            mailService.sendVerificationCodeAsync(email, code);
        } catch (TaskRejectedException e) {
            // 메일 풀이 가득 찼다(SMTP 장애 등). 응답은 그대로 두고 로그만 남긴다: 사용자는 다시 요청할 수 있다.
            log.warn("비밀번호 재설정 메일 제출 거부(메일 풀 포화)");
        }
    }

    private static void runAfterCommit(Runnable action) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            action.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                action.run();
            }
        });
    }

    /**
     * 비밀번호 재설정 인증코드를 검증한다.
     *
     * @param request 이메일, 인증코드
     */
    @Transactional
    public void verifyPasswordResetCode(PasswordResetVerifyRequest request) {
        PasswordResetCode resetCode = passwordResetCodeRepository
                .findByEmailAndVerifiedFalse(request.email())
                .orElseThrow(() -> new GeneralException(GeneralErrorCode.INVALID_RESET_CODE));

        if (resetCode.getExpiresAt().isBefore(LocalDateTime.now())) {
            throw new GeneralException(GeneralErrorCode.EXPIRED_RESET_CODE);
        }

        resetCode.incrementAttempt();

        if (resetCode.isMaxAttemptsExceeded()) {
            passwordResetCodeRepository.deleteByEmail(request.email());
            throw new GeneralException(GeneralErrorCode.INVALID_RESET_CODE);
        }

        if (!resetCode.getCode().equals(request.code())) {
            throw new GeneralException(GeneralErrorCode.INVALID_RESET_CODE);
        }

        resetCode.markVerified();
    }

    /**
     * 인증코드 검증 완료 후 새 비밀번호를 설정한다.
     *
     * @param request 이메일, 인증코드, 새 비밀번호, 비밀번호 확인
     */
    @Transactional
    public void resetPassword(PasswordResetRequest request) {
        PasswordResetCode resetCode = passwordResetCodeRepository
                .findByEmailAndVerifiedTrue(request.email())
                .orElseThrow(() -> new GeneralException(GeneralErrorCode.RESET_CODE_NOT_VERIFIED));

        if (!resetCode.getCode().equals(request.code())) {
            throw new GeneralException(GeneralErrorCode.INVALID_RESET_CODE);
        }

        if (resetCode.getExpiresAt().isBefore(LocalDateTime.now())) {
            throw new GeneralException(GeneralErrorCode.EXPIRED_RESET_CODE);
        }

        validatePasswordStrength(request.newPassword());
        validatePasswordMatch(request.newPassword(), request.confirmNewPassword());

        UserAccount user = userAccountRepository
                .findByEmail(request.email())
                .orElseThrow(() -> new GeneralException(GeneralErrorCode.EMAIL_NOT_FOUND));

        user.updatePassword(passwordEncoder.encode(request.newPassword()));
        passwordResetCodeRepository.deleteByEmail(request.email());
    }

    private void validateTerms(boolean agreeToTerms) {
        if (!agreeToTerms) {
            throw new GeneralException(GeneralErrorCode.TERMS_NOT_AGREED);
        }
    }

    private void validateEmailFormat(String email) {
        if (!EMAIL_PATTERN.matcher(email).matches()) {
            throw new GeneralException(GeneralErrorCode.INVALID_EMAIL_FORMAT);
        }
    }

    private void validateEmailDuplicate(String email) {
        if (userAccountRepository.existsByEmail(email)) {
            throw new GeneralException(GeneralErrorCode.EMAIL_DUPLICATE);
        }
    }

    private void validatePasswordStrength(String password) {
        if (!PASSWORD_PATTERN.matcher(password).matches()) {
            throw new GeneralException(GeneralErrorCode.PASSWORD_TOO_WEAK);
        }
    }

    private void validatePasswordMatch(String password, String confirmPassword) {
        if (!password.equals(confirmPassword)) {
            throw new GeneralException(GeneralErrorCode.PASSWORD_MISMATCH);
        }
    }
}
