package com.wmdb.security;

import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Spring Security 安全配置类
 * <p>
 * 负责配置无状态会话、可配置跨域白名单（B16）、CSRF 以及对请求的鉴权拦截规则。
 * </p>
 */
@Configuration
@EnableWebSecurity
@EnableMethodSecurity
public class SecurityConfig {

    private final JwtAuthenticationFilter jwtAuthenticationFilter;

    @Value("${wmdb.security.cors-allowed-origins:http://localhost:*,http://127.0.0.1:*,tauri://localhost,http://tauri.localhost,http://tauri.localhost:*,https://tauri.localhost,https://tauri.localhost:*,capacitor://localhost,https://localhost}")
    private String corsAllowedOrigins = "http://localhost:*,http://127.0.0.1:*,tauri://localhost,http://tauri.localhost,http://tauri.localhost:*,https://tauri.localhost,https://tauri.localhost:*,capacitor://localhost,https://localhost";

    @Value("${wmdb.metrics.prometheus-public:false}")
    private boolean prometheusPublic = false;

    public SecurityConfig(JwtAuthenticationFilter jwtAuthenticationFilter) {
        this.jwtAuthenticationFilter = jwtAuthenticationFilter;
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    /**
     * CORS 跨域配置（B16：通过 wmdb.security.cors-allowed-origins 配置，移除硬编码域名与浏览器扩展通配）
     */
    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        CorsConfiguration configuration = new CorsConfiguration();
        List<String> origins = Arrays.stream((corsAllowedOrigins != null ? corsAllowedOrigins : "").split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toList());
        if (origins.isEmpty()) {
            origins = Arrays.asList("http://localhost:*", "http://127.0.0.1:*");
        }
        configuration.setAllowedOriginPatterns(origins);
        configuration.setAllowedMethods(Arrays.asList("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
        configuration.setAllowedHeaders(Arrays.asList(
                "Authorization", "Content-Type", "X-Tenant-Id", "X-Requested-With", "Accept", "X-Pacer-CSRF", "X-Pacer-Step-Up", "Last-Event-ID"
        ));
        configuration.setExposedHeaders(Arrays.asList("Authorization", "Content-Disposition"));
        configuration.setAllowCredentials(true);
        configuration.setMaxAge(3600L);
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", configuration);
        return source;
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        CsrfTokenRequestAttributeHandler requestHandler = new CsrfTokenRequestAttributeHandler();
        requestHandler.setCsrfRequestAttributeName(null);

        http
            .cors(cors -> cors.configurationSource(corsConfigurationSource()))
            .csrf(csrf -> csrf.disable())
            .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .exceptionHandling(exceptions -> exceptions
                .authenticationEntryPoint((request, response, authException) -> {
                    response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                    response.setContentType("application/json;charset=UTF-8");
                    response.getWriter().write("{\"code\":\"A0220\", \"message\":\"登录身份已失效或未登录，请重新登录\"}");
                })
                .accessDeniedHandler((request, response, accessDeniedException) -> {
                    response.setStatus(HttpServletResponse.SC_FORBIDDEN);
                    response.setContentType("application/json;charset=UTF-8");
                    response.getWriter().write("{\"code\":\"A0301\", \"message\":\"权限不足，拒绝访问\"}");
                })
            )
            .authorizeHttpRequests(authz -> {
                authz.requestMatchers(HttpMethod.GET, "/api/v1/auth/crypto-config", "/api/v1/auth/public-config", "/api/v1/auth/health").permitAll()
                    .requestMatchers(HttpMethod.GET, "/api/v1/config/branding").permitAll()
                    .requestMatchers("/actuator/health", "/actuator/health/**").permitAll()
                    .requestMatchers("/api/v1/auth/**").permitAll()
                    .requestMatchers(HttpMethod.GET, "/api/v1/setup/status").permitAll()
                    .requestMatchers(HttpMethod.POST, "/api/v1/setup/init-admin").permitAll()
                    .requestMatchers("/api/v1/client/check-update", "/api/v1/client/latest").permitAll()
                    .requestMatchers("/api/v1/openapi/**").permitAll()
                    .requestMatchers("/api/v1/gitops/webhook/**").permitAll()
                    .requestMatchers("/api/v1/im/callback/**").permitAll()
                    .requestMatchers("/api/v1/hr/webhook/**").permitAll()
                    .requestMatchers("/scim/v2/**", "/api/scim/v2/**").permitAll()
                    .requestMatchers("/api/v1/admin/**").authenticated()
                    .requestMatchers("/api/v1/workflow/callback").authenticated();
                if (prometheusPublic) {
                    authz.requestMatchers("/actuator/prometheus").permitAll();
                }
                authz.anyRequest().authenticated();
            })
            .addFilterBefore(jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }
}
