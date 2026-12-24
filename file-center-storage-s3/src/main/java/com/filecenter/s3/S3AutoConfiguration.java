package com.filecenter.s3;

import com.filecenter.core.StorageFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "file-center.enabled", havingValue = "true", matchIfMissing = true)
public class S3AutoConfiguration {
    @Bean
    public StorageFactory s3StorageFactory() {
        return new S3StorageFactory();
    }
}
