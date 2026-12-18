package com.filecenter.admin;

import com.filecenter.spring.FileCenter;
import com.filecenter.spring.FileCenterAutoConfiguration;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.AutoConfigureAfter;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

@Configuration(proxyBeanMethods = false)
@AutoConfigureAfter(FileCenterAutoConfiguration.class)
@ConditionalOnBean(FileCenter.class)
@ConditionalOnProperty(prefix = "file-center.admin", name = "enabled", havingValue = "true")
public class FileCenterAdminAutoConfiguration {
    @Bean
    @ConditionalOnMissingBean
    public FileCenterAdminController fileCenterAdminController(
            FileCenter center, @Qualifier("fileCenterJdbcTemplate") JdbcTemplate jdbc) {
        return new FileCenterAdminController(center, jdbc);
    }
}
