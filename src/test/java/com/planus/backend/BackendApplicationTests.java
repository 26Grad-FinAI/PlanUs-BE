package com.planus.backend;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.orm.jpa.support.OpenEntityManagerInViewInterceptor;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest
@ActiveProfiles("test")
@Import(TestcontainersConfig.class)
class BackendApplicationTests {

    @Autowired
    ApplicationContext context;

    @Test
    void contextLoads() {}

    /**
     * OSIV가 꺼져 있어야 한다 (#210). 켜지면 웹 요청의 첫 커넥션을 응답 끝까지 쥐어 #188의 풀 교착 구조가 되살아난다.
     */
    @Test
    void openInViewIsDisabled() {
        assertThat(context.getBeanNamesForType(OpenEntityManagerInViewInterceptor.class)).isEmpty();
    }
}
