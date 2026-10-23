package io.kubefactory.api;

import io.kubefactory.installer.EtcdImportStorage;
import jakarta.servlet.MultipartConfigElement;
import java.io.IOException;
import org.springframework.boot.web.servlet.MultipartConfigFactory;
import org.springframework.context.annotation.*;
import org.springframework.util.unit.DataSize;

@Configuration
public class EtcdUploadConfiguration {
    @Bean
    EtcdUploadFilter etcdUploadFilter(EtcdImportStorage storage) { return new EtcdUploadFilter(storage); }
    @Bean
    MultipartConfigElement multipartConfigElement(EtcdImportStorage storage) throws IOException {
        MultipartConfigFactory factory = new MultipartConfigFactory();
        factory.setLocation(storage.spool().toString());
        factory.setMaxFileSize(DataSize.ofBytes(storage.limit()));
        factory.setMaxRequestSize(DataSize.ofBytes(storage.limit() + 1_048_576));
        factory.setFileSizeThreshold(DataSize.ofBytes(0));
        return factory.createMultipartConfig();
    }
}
