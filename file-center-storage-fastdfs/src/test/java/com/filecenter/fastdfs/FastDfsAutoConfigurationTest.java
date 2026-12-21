package com.filecenter.fastdfs;

import com.github.tobato.fastdfs.domain.conn.ConnectionPoolConfig;
import org.junit.Test;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.util.Collections;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

public class FastDfsAutoConfigurationTest {

    @Test
    public void validatesBorrowedConnectionsUnlessTheHostOverridesTheSetting() {
        StandardEnvironment defaults = new StandardEnvironment();
        ConnectionPoolConfig defaultConfig = new ConnectionPoolConfig();
        BeanPostProcessor processor =
                FastDfsAutoConfiguration.fastDfsConnectionPoolDefaults(defaults);

        assertSame(defaultConfig, processor.postProcessAfterInitialization(defaultConfig, "pool"));
        assertTrue(defaultConfig.getTestOnBorrow());

        StandardEnvironment explicit = new StandardEnvironment();
        explicit.getPropertySources().addFirst(new MapPropertySource("test",
                Collections.singletonMap("fdfs.pool.test-on-borrow", "false")));
        ConnectionPoolConfig disabledConfig = new ConnectionPoolConfig();
        FastDfsAutoConfiguration.fastDfsConnectionPoolDefaults(explicit)
                .postProcessAfterInitialization(disabledConfig, "pool");

        assertFalse(disabledConfig.getTestOnBorrow());
    }

    @Test
    public void appliesTheSafePoolDefaultWhenTheAutoConfigurationLoadsTheClient() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.register(FastDfsAutoConfiguration.class);
            context.refresh();

            assertTrue(context.getBean(ConnectionPoolConfig.class).getTestOnBorrow());
        }

        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test",
                    Collections.singletonMap("fdfs.pool.test-on-borrow", "false")));
            context.register(FastDfsAutoConfiguration.class);
            context.refresh();

            assertFalse(context.getBean(ConnectionPoolConfig.class).getTestOnBorrow());
        }
    }
}
