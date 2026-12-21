package com.getjobs.application.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import org.springframework.web.filter.CorsFilter;

/**
 * CORS跨域配置
 */
@Configuration
public class CorsConfig {
    private final int backendPort;

    public CorsConfig(@Value("${server.port:9527}") int backendPort) {
        this.backendPort = backendPort;
    }

    @Bean
    public CorsFilter corsFilter() {
        CorsConfiguration config = new CorsConfiguration();

        // 仅允许本地管理页面，避免其他网站读取配置、Cookie 或触发投递。
        for (String host : new String[]{"localhost", "127.0.0.1", "[::1]"}) {
            config.addAllowedOrigin("http://" + host + ":6866");
            config.addAllowedOrigin("http://" + host + ":" + backendPort);
        }

        // 允许所有请求头
        config.addAllowedHeader("*");

        // 允许所有请求方法
        config.addAllowedMethod("*");

        config.setAllowCredentials(false);

        // 预检请求的有效期，单位为秒
        config.setMaxAge(3600L);

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", config);

        return new CorsFilter(source);
    }
}
