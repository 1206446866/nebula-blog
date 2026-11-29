package com.nebula.start.config;

import com.nebula.auth.filter.JwtAuthenticationFilter;
import com.nebula.auth.provider.EmailAuthenticationProvider;
import com.nebula.auth.provider.PhoneAuthenticationProvider;
import com.nebula.auth.security.JwtAccessDeniedHandler;
import com.nebula.auth.security.JwtAuthenticationEntryPoint;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;


@Configuration
@EnableMethodSecurity
@RequiredArgsConstructor
public class SecurityConfig {
    private static final PathPatternRequestMatcher ARTICLE_QUESTION = PathPatternRequestMatcher.withDefaults()
            .matcher(HttpMethod.POST, "/articles/{articleId}/questions");
    private static final PathPatternRequestMatcher KNOWLEDGE_QUESTION = PathPatternRequestMatcher.withDefaults()
            .matcher(HttpMethod.POST, "/knowledge/questions");

    private final JwtAccessDeniedHandler jwtAccessDeniedHandler;
    private final JwtAuthenticationEntryPoint jwtAuthenticationEntryPoint;
    private final JwtAuthenticationFilter jwtAuthenticationFilter;

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http,
            com.nebula.common.security.ResourceGuard resources,
            com.nebula.common.security.RequestAdmissionGuard admission,
            com.nebula.common.security.RequestProtectionProperties requestLimits,
            com.nebula.common.util.ClientIpResolver ips,
            com.fasterxml.jackson.databind.ObjectMapper json) throws Exception {
        http

                .cors(Customizer.withDefaults())

                // 关闭CSRF
                .csrf(AbstractHttpConfigurer::disable)

                // 不使用Session
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))

                // 接口权限配置
                .authorizeHttpRequests(auth -> auth
                        // 容器错误转发只返回公开错误，不能把正文超时改写成未登录。
                        .dispatcherTypeMatchers(jakarta.servlet.DispatcherType.ERROR).permitAll()
                        // 问答流已在初次派发通过鉴权，容器收尾时无需重新读取身份。
                        .requestMatchers(request -> request.getDispatcherType() == jakarta.servlet.DispatcherType.ASYNC
                                && (ARTICLE_QUESTION.matches(request) || KNOWLEDGE_QUESTION.matches(request))).permitAll()
                        // 登录接口放行
                        .requestMatchers("/auth/login",
                                "/auth/register",
                                "/auth/email/captcha",
                                "/auth/email/verify").permitAll()
                        // 静态资源放行
                        .requestMatchers("/upload/**").permitAll()
                        .requestMatchers(GuestReadRequests.MATCHER).permitAll()
                        // 文档默认关闭；显式开启后也仅允许超级管理员携带有效Token访问。
                        .requestMatchers("/swagger-ui.html", "/swagger-ui/**", "/v3/api-docs/**").hasRole("SUPER_ADMIN")
                        // 其他请求需要认证
                        .anyRequest().authenticated())

                .exceptionHandling(exception -> exception.authenticationEntryPoint(jwtAuthenticationEntryPoint).accessDeniedHandler(jwtAccessDeniedHandler))
                // 添加JWT过滤器
                .addFilterBefore(jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter.class)
                .addFilterBefore(new RequestAdmissionFilter(admission, requestLimits, ips, json), JwtAuthenticationFilter.class)
                .addFilterAfter(new ResourceProtectionFilter(resources, ips, json), JwtAuthenticationFilter.class)
//               Security的表单登陆
                .formLogin(AbstractHttpConfigurer::disable)
//                HTTP 头基础认证入口Authorization: Basic base64(username:password)
                .httpBasic(AbstractHttpConfigurer::disable);
        return http.build();
    }

    @Bean
    public org.springframework.boot.web.servlet.FilterRegistrationBean<JwtAuthenticationFilter> jwtFilterRegistration() {
        // JWT仅在Security链内执行，避免容器自动注册后越过认证前保护再次执行。
        var registration = new org.springframework.boot.web.servlet.FilterRegistrationBean<>(jwtAuthenticationFilter);
        registration.setEnabled(false);
        return registration;
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public AuthenticationManager authenticationManager(UserDetailsService userDetailsService, PasswordEncoder passwordEncoder, EmailAuthenticationProvider emailAuthenticationProvider, PhoneAuthenticationProvider phoneAuthenticationProvider) {
        DaoAuthenticationProvider daoProvider = new DaoAuthenticationProvider(userDetailsService);
        daoProvider.setPasswordEncoder(passwordEncoder);
        return new ProviderManager(daoProvider, emailAuthenticationProvider, phoneAuthenticationProvider);
    }
}
