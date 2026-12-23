package com.junsmins.meetingpeek.agent;

import com.junsmins.meetingpeek.common.error.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration(proxyBeanMethods = false)
@EnableScheduling
class AgentConfig implements WebMvcConfigurer {
	@Bean
	ThreadPoolTaskScheduler agentExpiryScheduler() {
		var scheduler = new ThreadPoolTaskScheduler();
		scheduler.setThreadNamePrefix("agent-expiry-");
		return scheduler;
	}

	@Override
	public void addInterceptors(InterceptorRegistry registry) {
		registry.addInterceptor(new HandlerInterceptor() {
			@Override
			public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
				response.setHeader("Cache-Control", "no-store");
				if (request.getHeader("Authorization") != null || request.getHeader("Cookie") != null
						|| request.getCookies() != null && request.getCookies().length > 0) {
					throw new ApiException(HttpStatus.FORBIDDEN, "AGENT_HUMAN_AUTH_MIXED",
							"에이전트 요청에 사용자 인증 정보나 쿠키를 포함할 수 없습니다.");
				}
				return true;
			}
		}).addPathPatterns("/api/agent/**");
	}
}
