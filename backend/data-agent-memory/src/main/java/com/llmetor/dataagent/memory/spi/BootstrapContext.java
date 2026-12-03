package com.llmetor.dataagent.memory.spi;

import java.util.List;

/**
 * 开机预热上下文（L3 画像 + L2 场景目录摘要，不含完整正文，保护 Prompt Cache）。
 */
public record BootstrapContext(
        String personaMd,
        List<SceneNavItem> sceneNavItems,
        int totalActiveAtoms,
        int totalScenes
) {
    public static final BootstrapContext EMPTY = new BootstrapContext("", List.of(), 0, 0);

    public boolean isEmpty() {
        return (personaMd == null || personaMd.isBlank())
                && (sceneNavItems == null || sceneNavItems.isEmpty());
    }

    public record SceneNavItem(String agentScope, String sceneName, String summary, int heat) {
    }
}
