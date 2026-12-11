package com.llmetor.dataagent.dataagent.review.precheck.file;

import com.llmetor.dataagent.auth.service.HuaxiAuthService;
import com.llmetor.dataagent.dataagent.review.precheck.PrecheckProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 阶段 2 附件拉取组件装配（Token 管理器 / HTTP 下载器 / 只读对象存储拉取器）。
 */
@Slf4j
@Configuration
public class PrecheckFileFetchConfiguration {

    @Bean
    @ConditionalOnMissingBean(ServiceAccountTokenManager.class)
    public ServiceAccountTokenManager serviceAccountTokenManager(PrecheckProperties properties,
                                                                 ObjectProvider<HuaxiAuthService> authProvider) {
        PrecheckProperties.FileFetch cfg = properties.getFileFetch();
        HuaxiAuthService authService = authProvider.getIfAvailable();
        if (authService == null) {
            throw new IllegalStateException("HuaxiAuthService 未装配，service-account 拉取模式不可用");
        }
        log.info("[precheck-fetch] 服务账号 Token 管理器就绪 mode={} tokenValidDays={}",
                cfg.getMode(), cfg.getTokenValidDays());
        return new ServiceAccountTokenManager(authService,
                cfg.getServiceUsername(), cfg.getServicePassword(), cfg.getTokenValidDays());
    }

    @Bean
    @ConditionalOnMissingBean(HuaxiFileFetchService.ServiceFileDownloader.class)
    public HuaxiFileFetchService.ServiceFileDownloader restServiceAccountFileDownloader(PrecheckProperties properties) {
        PrecheckProperties.FileFetch cfg = properties.getFileFetch();
        long maxBytes = properties.getMaxFileSizeMb() * 1024L * 1024L;
        return new RestServiceAccountFileDownloader(
                cfg.getServiceBaseUrl(), cfg.getDownloadTimeoutSeconds(), maxBytes);
    }

    @Bean
    @ConditionalOnMissingBean(DirectStorageFileFetcher.class)
    public DirectStorageFileFetcher directStorageFileFetcher(PrecheckProperties properties) {
        DirectStorageFileFetcher fetcher = new DirectStorageFileFetcher(properties);
        fetcher.initClient(properties.getFileFetch());
        return fetcher;
    }
}
