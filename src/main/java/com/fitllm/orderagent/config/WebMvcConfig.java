package com.fitllm.orderagent.config;

import com.fitllm.orderagent.security.MerchantContextInterceptor;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
public class WebMvcConfig implements WebMvcConfigurer {

    private final MerchantContextInterceptor merchantContextInterceptor;

    public WebMvcConfig(MerchantContextInterceptor merchantContextInterceptor) {
        this.merchantContextInterceptor = merchantContextInterceptor;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(merchantContextInterceptor)
                .addPathPatterns("/api/**")
                .excludePathPatterns("/api/auth/**");
    }
}
