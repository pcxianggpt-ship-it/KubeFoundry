package io.kubefactory.credential;

import java.nio.file.Path;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import javax.crypto.SecretKey;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;

@Configuration
public class CredentialConfiguration {

    @Bean
    @Lazy
    public AesGcmCredentialCipher credentialCipher(
            @Value("${kubefactory.data-dir:data}") String dataDirectory,
            @Value("${kubefactory.storage.require-existing-master-key:false}") boolean requireExisting) {
        MasterKeyProvider keys = new MasterKeyProvider();
        Path directory = Path.of(dataDirectory);
        boolean existingDatabase = Files.exists(directory.resolve("kubefoundry.mv.db"), LinkOption.NOFOLLOW_LINKS)
                || Files.exists(directory.resolve("kubefactory.mv.db"), LinkOption.NOFOLLOW_LINKS);
        SecretKey masterKey = requireExisting || existingDatabase ? keys.loadExisting(directory)
                : keys.loadOrCreate(directory);
        return new AesGcmCredentialCipher(masterKey);
    }
}
