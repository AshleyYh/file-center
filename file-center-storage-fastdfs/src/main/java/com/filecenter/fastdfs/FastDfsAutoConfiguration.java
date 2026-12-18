package com.filecenter.fastdfs;

import com.filecenter.core.StorageFactory;
import com.filecenter.core.StorageProvider;
import com.github.tobato.fastdfs.FdfsClientConfig;
import com.github.tobato.fastdfs.service.AppendFileStorageClient;
import com.github.tobato.fastdfs.service.TrackerClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import java.util.Map;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "file-center.enabled", havingValue = "true", matchIfMissing = true)
public class FastDfsAutoConfiguration {
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnMissingBean(AppendFileStorageClient.class)
    @Import(FdfsClientConfig.class)
    static class ClientConfiguration { }

    @Bean
    public StorageFactory fastDfsStorageFactory(AppendFileStorageClient client, TrackerClient tracker,
            @Value("${fsstore.bucket:group1}") String defaultGroup) {
        return new StorageFactory() {
            @Override
            public String type() {
                return "fastdfs";
            }

            @Override
            public StorageProvider create(String id, Map<String, String> options) {
                return new FastDfsStorage(id, options.getOrDefault("group", defaultGroup), client, tracker);
            }
        };
    }
}
