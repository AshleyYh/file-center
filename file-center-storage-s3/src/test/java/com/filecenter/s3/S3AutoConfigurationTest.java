package com.filecenter.s3;

import com.filecenter.core.StorageFactory;
import org.junit.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;

import java.util.Collections;

import static org.junit.Assert.assertEquals;

public class S3AutoConfigurationTest {
    @Test
    public void registersS3StorageFactoryWhenFileCenterIsEnabled() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.register(S3AutoConfiguration.class);
            context.refresh();
            assertEquals("s3", context.getBean(StorageFactory.class).type());
        }
    }

    @Test
    public void staysDisabledWhenFileCenterIsDisabled() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test",
                    Collections.singletonMap("file-center.enabled", "false")));
            context.register(S3AutoConfiguration.class);
            context.refresh();
            assertEquals(0, context.getBeansOfType(StorageFactory.class).size());
        }
    }
}
