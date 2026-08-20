package com.ssafy.ecosim.global.config;

import net.javacrumbs.shedlock.core.LockProvider;
import net.javacrumbs.shedlock.provider.redis.spring.RedisLockProvider;
import net.javacrumbs.shedlock.spring.annotation.EnableSchedulerLock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;

/**
 * K8s 멀티 Pod 환경에서 같은 @Scheduled 작업이 각 Pod에서 동시에 실행되는 것을 막기 위한 분산 락 설정.
 * Redis를 락 저장소로 사용해 별도 DB 테이블 없이 스케줄 중복 실행을 제어한다.
 */
@Configuration
@EnableSchedulerLock(defaultLockAtMostFor = "PT30S")
public class ShedLockConfig {

    @Bean
    public LockProvider lockProvider(RedisConnectionFactory connectionFactory) {
        return new RedisLockProvider(connectionFactory, "ecosim");
    }
}
