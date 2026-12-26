package com.planus.backend.domain.auth.service;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.planus.backend.domain.auth.converter.AuthConverter;
import com.planus.backend.domain.auth.dto.LoginResponse;
import com.planus.backend.domain.auth.dto.SocialLoginRequest;
import com.planus.backend.domain.user.UserAccountPersister;
import com.planus.backend.domain.user.entity.AuthProvider;
import com.planus.backend.domain.user.entity.UserAccount;
import com.planus.backend.domain.user.repository.UserAccountRepository;
import com.planus.backend.global.apiPayload.code.GeneralErrorCode;
import com.planus.backend.global.apiPayload.exception.GeneralException;
import com.planus.backend.global.security.JwtProvider;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

/** Kakao OAuth2 SDK(access_token 검증) 방식 소셜 로그인 서비스. */
@Slf4j
@Service
public class KakaoOAuthService {

    private final UserAccountRepository userAccountRepository;
    private final UserAccountPersister userAccountPersister;
    private final JwtProvider jwtProvider;
    private final RestClient restClient;
    private final TransactionTemplate transactionTemplate;
    private final String userinfoUri;
    private final String tokenInfoUri;
    private final Long appId;

    public KakaoOAuthService(
            UserAccountRepository userAccountRepository,
            UserAccountPersister userAccountPersister,
            JwtProvider jwtProvider,
            RestClient restClient,
            PlatformTransactionManager transactionManager,
            @Value("${planus.oauth2.kakao.userinfo-uri}") String userinfoUri,
            @Value("${planus.oauth2.kakao.token-info-uri}") String tokenInfoUri,
            @Value("${planus.oauth2.kakao.app-id}") Long appId) {
        this.userAccountRepository = userAccountRepository;
        this.userAccountPersister = userAccountPersister;
        this.jwtProvider = jwtProvider;
        this.restClient = restClient;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.userinfoUri = userinfoUri;
        this.tokenInfoUri = tokenInfoUri;
        this.appId = appId;
    }

    /**
     * Kakao SDK가 발급한 access_token으로 로그인을 처리한다.
     *
     * <p>access_token의 앱 ID를 검증한 뒤, Kakao userinfo API를 호출해 사용자 정보를 조회하고,
     * 신규 사용자면 가입 처리하고 기존 사용자면 로그인 처리하여 JWT를 발급한다.</p>
     *
     * @param request 클라이언트 SDK가 발급한 access_token (idToken 필드에 담김)
     * @return 사용자 정보 및 JWT 토큰
     */
    public LoginResponse login(SocialLoginRequest request) {
        // 외부(Kakao) 호출은 트랜잭션 밖에서 한다. 트랜잭션 안에서 부르면 Kakao 가 느릴 때
        // 응답을 기다리는 동안 DB 커넥션을 붙잡아 다른 API 까지 막는다 (#188).
        verifyTokenAppId(request.idToken());
        KakaoUserInfo userInfo = fetchUserInfo(request.idToken());
        // 신규 가입(REQUIRES_NEW 저장)도 트랜잭션 밖에서 한다. 바깥 트랜잭션이 커넥션을 쥔 채 저장용 두 번째
        // 커넥션을 기다리면, 신규 가입이 풀 크기(10) 이상 동시에 올 때 풀 교착이 된다 (#188).
        findOrCreateUser(userInfo);
        return transactionTemplate.execute(status -> {
            UserAccount user = userAccountRepository
                    .findByProviderAndProviderId(AuthProvider.KAKAO, String.valueOf(userInfo.id()))
                    .orElseThrow(() -> new GeneralException(GeneralErrorCode.INTERNAL_SERVER_ERROR));

            String jwtAccessToken = jwtProvider.generateAccessToken(user.getId());
            String jwtRefreshToken = jwtProvider.generateRefreshToken(user.getId());
            user.updateRefreshToken(jwtProvider.hashToken(jwtRefreshToken));

            return AuthConverter.toLoginResponse(user, jwtAccessToken, jwtRefreshToken);
        });
    }

    /**
     * Kakao access_token_info endpoint를 호출해 토큰이 우리 앱에서 발급된 것인지 검증한다.
     *
     * @throws GeneralException app_id 불일치 또는 4xx 시 INVALID_CREDENTIALS, 5xx·타임아웃 시 SOCIAL_LOGIN_UNAVAILABLE
     */
    void verifyTokenAppId(String accessToken) {
        try {
            KakaoTokenInfo tokenInfo = restClient
                    .get()
                    .uri(tokenInfoUri)
                    .header("Authorization", "Bearer " + accessToken)
                    .retrieve()
                    .body(KakaoTokenInfo.class);

            if (tokenInfo == null || !appId.equals(tokenInfo.appId())) {
                log.warn(
                        "[KakaoOAuth] app_id mismatch. expected={}, actual={}",
                        appId,
                        tokenInfo != null ? tokenInfo.appId() : null);
                throw new GeneralException(GeneralErrorCode.INVALID_CREDENTIALS);
            }
        } catch (HttpClientErrorException e) {
            log.warn(
                    "[KakaoOAuth] verifyTokenAppId failed. status={}, body={}",
                    e.getStatusCode(),
                    e.getResponseBodyAsString());
            throw new GeneralException(GeneralErrorCode.INVALID_CREDENTIALS, e);
        } catch (HttpServerErrorException | ResourceAccessException e) {
            log.warn("[KakaoOAuth] verifyTokenAppId failed. cause={}", e.getMessage());
            throw new GeneralException(GeneralErrorCode.SOCIAL_LOGIN_UNAVAILABLE, e);
        }
    }

    /**
     * Kakao userinfo endpoint를 호출해 사용자 정보를 조회한다.
     *
     * @throws GeneralException 4xx 응답이면 INVALID_CREDENTIALS, 5xx·타임아웃이면 SOCIAL_LOGIN_UNAVAILABLE
     */
    KakaoUserInfo fetchUserInfo(String accessToken) {
        try {
            KakaoUserInfo userInfo = restClient
                    .get()
                    .uri(userinfoUri)
                    .header("Authorization", "Bearer " + accessToken)
                    .retrieve()
                    .body(KakaoUserInfo.class);

            if (userInfo == null || userInfo.id() == null) {
                throw new GeneralException(GeneralErrorCode.INVALID_CREDENTIALS);
            }
            return userInfo;
        } catch (HttpClientErrorException e) {
            log.warn(
                    "[KakaoOAuth] fetchUserInfo failed. status={}, body={}",
                    e.getStatusCode(),
                    e.getResponseBodyAsString());
            throw new GeneralException(GeneralErrorCode.INVALID_CREDENTIALS, e);
        } catch (HttpServerErrorException | ResourceAccessException e) {
            log.warn("[KakaoOAuth] fetchUserInfo failed. cause={}", e.getMessage());
            throw new GeneralException(GeneralErrorCode.SOCIAL_LOGIN_UNAVAILABLE, e);
        }
    }

    /** 기존 Kakao 사용자를 조회하고, 없으면 신규 가입 처리한다. */
    private UserAccount findOrCreateUser(KakaoUserInfo userInfo) {
        String providerId = String.valueOf(userInfo.id());
        return userAccountRepository
                .findByProviderAndProviderId(AuthProvider.KAKAO, providerId)
                .orElseGet(() -> createUser(userInfo, providerId));
    }

    /**
     * 신규 Kakao 사용자를 저장한다.
     *
     * <p>동시 요청으로 중복 삽입이 발생하면 이미 저장된 사용자를 반환한다.</p>
     *
     * @throws GeneralException 동일 이메일로 다른 provider 계정이 존재하면 SOCIAL_LOGIN_EMAIL_CONFLICT
     */
    private UserAccount createUser(KakaoUserInfo userInfo, String providerId) {
        KakaoAccount kakaoAccount = userInfo.kakaoAccount();
        String email = kakaoAccount != null ? kakaoAccount.email() : null;

        if (email != null) {
            userAccountRepository.findByEmail(email).ifPresent(existing -> {
                throw new GeneralException(GeneralErrorCode.SOCIAL_LOGIN_EMAIL_CONFLICT);
            });
        }

        String nickname = Optional.ofNullable(kakaoAccount)
                .map(KakaoAccount::profile)
                .map(KakaoProfile::nickname)
                .orElse("카카오 사용자");

        try {
            userAccountPersister.saveAndFlush(UserAccount.builder()
                    .email(email)
                    .nickname(nickname)
                    .provider(AuthProvider.KAKAO)
                    .providerId(providerId)
                    .build());
        } catch (DataIntegrityViolationException e) {
            // 동시 요청으로 중복 삽입 발생 시 이미 저장된 사용자를 반환한다.
        }
        return userAccountRepository
                .findByProviderAndProviderId(AuthProvider.KAKAO, providerId)
                .orElseThrow(() -> new GeneralException(GeneralErrorCode.INTERNAL_SERVER_ERROR));
    }

    record KakaoTokenInfo(@JsonProperty("app_id") Long appId) {}

    record KakaoUserInfo(Long id, @JsonProperty("kakao_account") KakaoAccount kakaoAccount) {}

    record KakaoAccount(
            String email,
            @JsonProperty("is_email_verified") Boolean emailVerified,
            @JsonProperty("is_email_valid") Boolean emailValid,
            KakaoProfile profile) {}

    record KakaoProfile(String nickname) {}
}
