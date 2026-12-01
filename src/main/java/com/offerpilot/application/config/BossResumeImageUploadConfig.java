package com.offerpilot.application.config;

import jakarta.servlet.MultipartConfigElement;
import org.springframework.boot.web.servlet.MultipartConfigFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.unit.DataSize;

/** 在 Java 中设置上传限制，避免要求用户修改 application.yaml。 */
@Configuration
public class BossResumeImageUploadConfig {

    @Bean
    public MultipartConfigElement multipartConfigElement() {
        MultipartConfigFactory factory = new MultipartConfigFactory();
        // Boss 的「上传附件简历」入口限制 20M，这里与之对齐（PDF 简历通常 1-3M）
        factory.setMaxFileSize(DataSize.ofMegabytes(20));
        // multipart 本身有少量边界和请求头开销，请求上限需要略大于文件上限。
        factory.setMaxRequestSize(DataSize.ofMegabytes(21));
        return factory.createMultipartConfig();
    }
}
