package com.sqlmanager.config;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Web MVC 配置
 * - CORS 跨域（允许前端 localhost:3010 访问）
 * - JWT 拦截器注册
 */
@Configuration
public class WebMvcConfig implements WebMvcConfigurer {

    @Autowired
    private JwtInterceptor jwtInterceptor;

    @Autowired
    private RoleAuthorizationInterceptor roleAuthorizationInterceptor;

    @Autowired
    private ProjectAclInterceptor projectAclInterceptor;

    @Autowired
    private AllowedOrigins allowedOrigins;

    /**
     * 跨域配置
     */
    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/**")
                .allowedOrigins(allowedOrigins.values())
                .allowedMethods("GET", "POST", "PUT", "DELETE", "OPTIONS")
                .allowedHeaders("*")
                .allowCredentials(false)
                .maxAge(3600);
    }

    /**
     * 拦截器配置
     */
    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(jwtInterceptor)
                .addPathPatterns("/**")
                .excludePathPatterns(PublicEndpointPaths.mvcExclusionPatterns());
        registry.addInterceptor(roleAuthorizationInterceptor)
                .addPathPatterns("/**")
                .excludePathPatterns(PublicEndpointPaths.mvcExclusionPatterns());
        // EXP-15A: project-scoped authorization runs before any controller or JDBC work.
        registry.addInterceptor(projectAclInterceptor)
                .addPathPatterns("/**")
                .excludePathPatterns(PublicEndpointPaths.mvcExclusionPatterns());
    }
}
