package com.llmetor.dataagent.common.docinspect;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 架构零耦合门禁测试：验证 common.docinspect 包内严禁引用任何业务包或业务概念词汇。
 */
class DocInspectorArchitectureTest {

    private static final List<String> FORBIDDEN_IMPORTS = List.of(
            "com.llmetor.dataagent.dataagent.action.review",
            "com.llmetor.dataagent.dataagent.action.fill",
            "com.llmetor.dataagent.review",
            "com.llmetor.dataagent.dataagent.file",
            "com.llmetor.dataagent.auth"
    );

    private static final List<String> FORBIDDEN_BIZ_WORDS = List.of(
            "ledgerId", "taskId", "pmOpinion", "categoryCode", "doc_file_entry", "doc_ledger"
    );

    @Test
    void commonDocInspectPackageHasZeroBusinessDependencies() throws IOException {
        Path root = Path.of("src", "main", "java", "com", "llmetor", "dataagent", "common", "docinspect");
        assertTrue(Files.isDirectory(root), "未找到公用包源码目录: " + root.toAbsolutePath());

        List<Path> javaFiles;
        try (Stream<Path> walk = Files.walk(root)) {
            javaFiles = walk.filter(p -> p.toString().endsWith(".java")).toList();
        }
        assertFalse(javaFiles.isEmpty(), "common.docinspect 目录下应存在源码文件");

        for (Path file : javaFiles) {
            String content = Files.readString(file, StandardCharsets.UTF_8);
            for (String forbiddenImport : FORBIDDEN_IMPORTS) {
                assertFalse(content.contains("import " + forbiddenImport),
                        "公用包禁止引入业务依赖 [" + forbiddenImport + "]，违规文件: " + file);
            }
            for (String forbiddenWord : FORBIDDEN_BIZ_WORDS) {
                assertFalse(content.contains(forbiddenWord),
                        "公用包禁止出现业务词汇 [" + forbiddenWord + "]，违规文件: " + file);
            }
        }
    }
}
