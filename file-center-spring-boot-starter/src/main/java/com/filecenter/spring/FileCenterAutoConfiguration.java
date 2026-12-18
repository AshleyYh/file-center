package com.filecenter.spring;

import com.filecenter.core.FileIdentityProvider;
import com.filecenter.core.FilePermissionProvider;
import com.filecenter.core.StorageFactory;
import com.filecenter.core.StorageProvider;
import com.filecenter.persistence.FileStore;
import com.filecenter.persistence.RedisTicketStore;
import com.filecenter.persistence.TicketStore;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.AutoConfigureAfter;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.JdbcTemplateAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

import javax.sql.DataSource;
import java.util.List;

@Configuration(proxyBeanMethods = false)
@AutoConfigureAfter({JdbcTemplateAutoConfiguration.class, RedisAutoConfiguration.class})
@ConditionalOnProperty(name = "file-center.enabled", havingValue = "true", matchIfMissing = true)
public class FileCenterAutoConfiguration {
    @Bean
    @ConditionalOnMissingBean(name = "fileCenterJdbcTemplate")
    public JdbcTemplate fileCenterJdbcTemplate(BeanFactory beans, Environment env) {
        String name = env.getProperty("file-center.data-source-bean");
        DataSource dataSource = StringUtils.hasText(name) ? beans.getBean(name, DataSource.class) : beans.getBean(DataSource.class);
        return new JdbcTemplate(dataSource);
    }

    @Bean
    @ConditionalOnMissingBean(TicketStore.class)
    @ConditionalOnProperty(name = "file-center.auth.signed-url-enabled", havingValue = "true", matchIfMissing = true)
    public TicketStore fileCenterTicketStore(RedisConnectionFactory factory) {
        return new RedisTicketStore(new StringRedisTemplate(factory));
    }

    @Bean
    public FileCenter fileCenter(Environment env, @Qualifier("fileCenterJdbcTemplate") JdbcTemplate jdbc,
                                 ObjectProvider<FileIdentityProvider> identity, ObjectProvider<FilePermissionProvider> policy,
                                 ObjectProvider<TicketStore> tickets, List<StorageFactory> factories, List<StorageProvider> providers) {
        FileCenterSettings settings = new FileCenterSettings(env);
        StorageRegistry storage = new StorageRegistry(settings, factories, providers);
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()));
        FileStore db = new FileStore(jdbc, tx, settings.project, settings.logging);
        FileAccess access = new FileAccess(settings, db, storage, identity.getIfAvailable(), policy.getIfAvailable());
        return new FileCenter(access, tickets.getIfAvailable());
    }

    @Bean
    public Jobs fileCenterJobs(FileCenter center) {
        return new Jobs(center.access.db, center.uploads, center.packages, center.lifecycle);
    }

    @Bean
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    public FileCenterController fileCenterController(FileCenter center) {
        return new FileCenterController(center);
    }

    @Bean
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    public FileCenterErrors fileCenterErrors() {
        return new FileCenterErrors();
    }
}
