package com.llmetor.dataagent.memory.config;

import com.llmetor.dataagent.memory.adapter.noop.NoopLongTermMemory;
import com.llmetor.dataagent.memory.adapter.pgnative.MemoryCaptureDispatcher;
import com.llmetor.dataagent.memory.adapter.pgnative.MemoryDistillPipeline;
import com.llmetor.dataagent.memory.adapter.pgnative.MemorySchemaInitializer;
import com.llmetor.dataagent.memory.adapter.pgnative.MemorySweepJob;
import com.llmetor.dataagent.memory.adapter.pgnative.PgMemoryManagementService;
import com.llmetor.dataagent.memory.adapter.pgnative.PgNativeLongTermMemory;
import com.llmetor.dataagent.memory.hook.MemoryCaptureCollector;
import com.llmetor.dataagent.memory.hook.MemoryPromptContributor;
import com.llmetor.dataagent.memory.hook.MemoryToolProvider;
import com.llmetor.dataagent.memory.service.InMemoryBootstrapCache;
import com.llmetor.dataagent.memory.service.MemoryResilientChatExecutor;
import com.llmetor.dataagent.memory.service.MemoryToggleService;
import com.llmetor.dataagent.memory.service.RedisMemoryBootstrapCache;
import com.llmetor.dataagent.memory.spi.DistillModelProvider;
import com.llmetor.dataagent.memory.spi.LongTermMemoryPort;
import com.llmetor.dataagent.memory.spi.MemoryBootstrapCache;
import com.llmetor.dataagent.memory.spi.MemoryEmbeddingProvider;
import com.llmetor.dataagent.memory.spi.MemoryTenantResolver;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.util.Optional;

/**
 * 长期记忆自动装配：
 * <ul>
 *   <li>{@code data-agent.memory.enabled=false}：仅装配 Noop 实现与空挂点，零表操作、零线程开销；</li>
 *   <li>{@code data-agent.memory.enabled=true}（默认）：装配 pg-native 引擎、热开关、蒸馏流水线、SweepJob 与管理服务。</li>
 * </ul>
 */
@Slf4j
@AutoConfiguration
@EnableConfigurationProperties(MemoryProperties.class)
public class MemoryAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public MemoryTenantResolver defaultMemoryTenantResolver() {
        return userId -> "0";
    }

    @Bean
    @ConditionalOnMissingBean
    public MemoryEmbeddingProvider noopMemoryEmbeddingProvider() {
        return new MemoryEmbeddingProvider() {
            @Override
            public boolean isAvailable() {
                return false;
            }

            @Override
            public float[] embed(String text) {
                return null;
            }
        };
    }

    @Bean
    @ConditionalOnMissingBean
    public DistillModelProvider emptyDistillModelProvider() {
        return code -> Optional.empty();
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(StringRedisTemplate.class)
    static class RedisCacheConfig {
        @Bean
        @ConditionalOnMissingBean(MemoryBootstrapCache.class)
        public MemoryBootstrapCache memoryBootstrapCache(ObjectProvider<StringRedisTemplate> redisProvider) {
            StringRedisTemplate redis = redisProvider.getIfAvailable();
            if (redis != null) {
                return new RedisMemoryBootstrapCache(redis);
            }
            return new InMemoryBootstrapCache();
        }
    }

    @Bean
    @ConditionalOnMissingBean(MemoryBootstrapCache.class)
    public MemoryBootstrapCache fallbackBootstrapCache() {
        return new InMemoryBootstrapCache();
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(prefix = "data-agent.memory", name = "enabled", havingValue = "true", matchIfMissing = true)
    static class PgNativeMemoryConfig {

        @Bean
        public MemorySchemaInitializer memorySchemaInitializer(DataSource dataSource, MemoryProperties properties) {
            MemorySchemaInitializer initializer = new MemorySchemaInitializer(dataSource, properties);
            initializer.initSchema();
            return initializer;
        }

        @Bean
        public MemoryToggleService memoryToggleService(DataSource dataSource,
                                                       MemoryProperties properties,
                                                       MemoryBootstrapCache bootstrapCache,
                                                       MemorySchemaInitializer schemaInitializer) {
            return new MemoryToggleService(new JdbcTemplate(dataSource), properties, bootstrapCache);
        }

        @Bean
        public MemoryResilientChatExecutor memoryResilientChatExecutor(DistillModelProvider distillModelProvider,
                                                                       MemoryProperties properties) {
            return new MemoryResilientChatExecutor(distillModelProvider, properties);
        }

        @Bean
        public PgNativeLongTermMemory pgNativeLongTermMemory(DataSource dataSource,
                                                             MemoryProperties properties,
                                                             MemoryToggleService toggleService,
                                                             MemoryEmbeddingProvider embeddingProvider,
                                                             MemoryBootstrapCache bootstrapCache,
                                                             MemorySchemaInitializer schemaInitializer) {
            return new PgNativeLongTermMemory(
                    new JdbcTemplate(dataSource),
                    properties,
                    toggleService,
                    embeddingProvider,
                    bootstrapCache,
                    schemaInitializer.isPostgres(),
                    schemaInitializer.isPgvectorAvailable(),
                    schemaInitializer.isPgTrgmAvailable());
        }

        @Bean
        public MemoryDistillPipeline memoryDistillPipeline(DataSource dataSource,
                                                           MemoryProperties properties,
                                                           MemoryToggleService toggleService,
                                                           MemoryResilientChatExecutor chatExecutor,
                                                           MemoryEmbeddingProvider embeddingProvider,
                                                           PgNativeLongTermMemory memoryPort,
                                                           MemoryBootstrapCache bootstrapCache,
                                                           MemorySchemaInitializer schemaInitializer) {
            MemoryDistillPipeline pipeline = new MemoryDistillPipeline(
                    new JdbcTemplate(dataSource),
                    properties,
                    toggleService,
                    chatExecutor,
                    embeddingProvider,
                    memoryPort,
                    bootstrapCache,
                    schemaInitializer.isPostgres(),
                    schemaInitializer.isPgvectorAvailable());
            // Setter 注入：支撑 saveAtom 显式主动存档（避免构造函数循环依赖）
            memoryPort.setDistillPipeline(pipeline);
            return pipeline;
        }

        @Bean
        public MemoryCaptureDispatcher memoryCaptureDispatcher(MemoryDistillPipeline pipeline,
                                                               MemoryProperties properties,
                                                               PgNativeLongTermMemory memoryPort) {
            MemoryCaptureDispatcher dispatcher = new MemoryCaptureDispatcher(pipeline, properties);
            memoryPort.setCaptureDispatcher(dispatcher);
            return dispatcher;
        }

        @Bean
        public MemorySweepJob memorySweepJob(DataSource dataSource,
                                             MemoryProperties properties,
                                             MemoryToggleService toggleService,
                                             MemoryDistillPipeline pipeline) {
            return new MemorySweepJob(new JdbcTemplate(dataSource), properties, toggleService, pipeline);
        }

        @Bean
        public PgMemoryManagementService pgMemoryManagementService(DataSource dataSource,
                                                                   MemoryProperties properties,
                                                                   MemoryToggleService toggleService,
                                                                   LongTermMemoryPort memoryPort,
                                                                   MemoryBootstrapCache bootstrapCache,
                                                                   MemoryEmbeddingProvider embeddingProvider,
                                                                   MemorySchemaInitializer schemaInitializer,
                                                                   MemoryDistillPipeline distillPipeline) {
            return new PgMemoryManagementService(
                    new JdbcTemplate(dataSource),
                    properties,
                    toggleService,
                    memoryPort,
                    bootstrapCache,
                    embeddingProvider,
                    schemaInitializer.isPostgres(),
                    schemaInitializer.isPgvectorAvailable(),
                    distillPipeline);
        }

        @Bean
        public MemoryCaptureCollector memoryCaptureCollector(LongTermMemoryPort memoryPort,
                                                             MemoryTenantResolver tenantResolver,
                                                             DataSource dataSource) {
            return new MemoryCaptureCollector(memoryPort, tenantResolver, new JdbcTemplate(dataSource));
        }
    }

    @Bean
    @ConditionalOnMissingBean(LongTermMemoryPort.class)
    public LongTermMemoryPort noopLongTermMemory() {
        log.info("[memory] 长期记忆模块已硬关闭 (NoopLongTermMemory)");
        return new NoopLongTermMemory();
    }

    @Bean
    @ConditionalOnMissingBean
    public MemoryPromptContributor memoryPromptContributor(LongTermMemoryPort memoryPort,
                                                           MemoryProperties properties,
                                                           MemoryBootstrapCache bootstrapCache) {
        return new MemoryPromptContributor(memoryPort, properties, bootstrapCache);
    }

    @Bean
    @ConditionalOnMissingBean
    public MemoryToolProvider memoryToolProvider(LongTermMemoryPort memoryPort,
                                                 MemoryProperties properties,
                                                 MemoryTenantResolver tenantResolver) {
        return new MemoryToolProvider(memoryPort, properties, tenantResolver);
    }
}
