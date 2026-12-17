package uk.gov.companieshouse.addresslookup.lambda.extraction.service;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import uk.gov.companieshouse.addresslookup.lambda.shared.acquisition.ExtractionProperties;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ExtractionProperties.class)
public class ExtractionConfiguration {}
