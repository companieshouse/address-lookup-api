package uk.gov.companieshouse.addresslookup.lambda.shared.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;

import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.ssm.SsmClient;

import uk.gov.companieshouse.release.model.ReleaseJson;

/** Clients are reused for the lifetime of a Lambda execution environment. */
@Configuration(proxyBeanMethods = false)
@Lazy
public class AwsClientsConfiguration {
    @Bean(destroyMethod = "close")
    S3Client s3Client() {
        return S3Client.create();
    }

    @Bean(destroyMethod = "close")
    EventBridgeClient eventBridgeClient() {
        return EventBridgeClient.create();
    }

    @Bean(destroyMethod = "close")
    SsmClient ssmClient() {
        return SsmClient.create();
    }

    @Bean(destroyMethod = "close")
    SecretsManagerClient secretsManagerClient() {
        return SecretsManagerClient.create();
    }

    @Bean
    ObjectMapper releaseObjectMapper() {
        return ReleaseJson.MAPPER;
    }
}
