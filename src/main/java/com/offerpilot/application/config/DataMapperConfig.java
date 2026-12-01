package com.offerpilot.application.config;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.context.annotation.Configuration;

/**
 * MyBatis Mapper配置
 * 扫描 com.offerpilot.application.mapper 包下的所有 Mapper接口
 */
@Configuration
@MapperScan("com.offerpilot.application.mapper")
public class DataMapperConfig {
}
