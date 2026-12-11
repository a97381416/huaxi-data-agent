package com.llmetor.dataagent.common.docinspect;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.llmetor.dataagent.common.docinspect.parser.LayeredDocParser;
import com.llmetor.dataagent.common.docinspect.parser.PageTextBudgetTrimmer;
import com.llmetor.dataagent.common.docinspect.parser.ScanPageDetector;
import com.llmetor.dataagent.common.docinspect.vision.HsvSealPreFilter;
import com.llmetor.dataagent.common.docinspect.vision.KeyPageSelector;
import com.llmetor.dataagent.common.docinspect.vision.PdfPageRenderer;
import com.llmetor.dataagent.common.docinspect.vision.SealAndOcrEngine;
import com.llmetor.dataagent.common.docinspect.vision.VisionModelClient;
import org.apache.tika.Tika;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 公用文档核验包 Spring 装配配置。
 *
 * <p>核心领域类保持纯 Java 构造，无 Spring 强耦合；此处通过 {@link ObjectProvider} 宽松注入
 * 可选 {@link VisionModelClient} SPI（未配置视觉模型密钥时自动以优雅降级模式运行）。
 */
@Configuration
public class DocInspectAutoConfiguration {

    @Bean
    public DocInspector docInspector(ObjectProvider<VisionModelClient> visionModelClientProvider,
                                     ObjectProvider<ObjectMapper> objectMapperProvider) {
        ScanPageDetector scanPageDetector = new ScanPageDetector();
        PageTextBudgetTrimmer trimmer = new PageTextBudgetTrimmer();
        LayeredDocParser layeredDocParser = new LayeredDocParser(scanPageDetector, trimmer, new Tika());

        VisionModelClient visionClient = visionModelClientProvider.getIfAvailable();
        ObjectMapper objectMapper = objectMapperProvider.getIfAvailable(ObjectMapper::new);

        SealAndOcrEngine sealAndOcrEngine = new SealAndOcrEngine(
                new KeyPageSelector(),
                new PdfPageRenderer(),
                new HsvSealPreFilter(),
                visionClient,
                objectMapper
        );
        return new DocInspector(layeredDocParser, trimmer, sealAndOcrEngine);
    }
}
