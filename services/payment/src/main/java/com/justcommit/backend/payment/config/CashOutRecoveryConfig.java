package com.justcommit.backend.payment.config;

import com.justcommit.backend.payment.application.recovery.CashOutRecoveryProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties(CashOutRecoveryProperties.class)
public class CashOutRecoveryConfig {
}
