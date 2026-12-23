package uk.gov.companieshouse.addresslookup.lambda.upload.config;

import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.PropertySource;
import uk.gov.companieshouse.addresslookup.lambda.shared.runtime.AwsClientsConfiguration;
import uk.gov.companieshouse.addresslookup.lambda.upload.service.UploadService;

/**
 * Composition root: a non-web Spring context, without JPA. The platform injects the environment
 * variables before the process starts; upload.properties maps them onto {@link UploadProperties}.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(UploadProperties.class)
@Import({AwsClientsConfiguration.class, UploadService.class})
@PropertySource("classpath:upload.properties")
public class UploadApplication {
    private UploadApplication() {}

    public static <T> T start(Class<T> entryService) {
        var context =
                new SpringApplicationBuilder(UploadApplication.class)
                        .web(WebApplicationType.NONE)
                        // banner-mode in upload.properties cannot suppress the banner: @PropertySource
                        // loads after SpringApplication has decided whether to print it.
                        .bannerMode(Banner.Mode.OFF)
                        .run();
        return context.getBean(entryService);
    }
}
