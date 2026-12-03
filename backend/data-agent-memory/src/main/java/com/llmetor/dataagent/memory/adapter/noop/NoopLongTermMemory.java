package com.llmetor.dataagent.memory.adapter.noop;

import com.llmetor.dataagent.memory.spi.BootstrapContext;
import com.llmetor.dataagent.memory.spi.ClearReport;
import com.llmetor.dataagent.memory.spi.ConversationSnippet;
import com.llmetor.dataagent.memory.spi.LongTermMemoryPort;
import com.llmetor.dataagent.memory.spi.MemoryAtomHit;
import com.llmetor.dataagent.memory.spi.MemoryScope;
import com.llmetor.dataagent.memory.spi.SaveAtomRequest;
import com.llmetor.dataagent.memory.spi.SaveAtomResult;
import com.llmetor.dataagent.memory.spi.TurnRecord;

import java.util.List;
import java.util.Optional;

/**
 * 硬关闭（data-agent.memory.enabled=false）时的零开销空实现。
 */
public class NoopLongTermMemory implements LongTermMemoryPort {

    @Override
    public boolean isEffectiveEnabled(String tenantId, String userId) {
        return false;
    }

    @Override
    public BootstrapContext loadBootstrap(MemoryScope scope, int maxScenes, int maxPersonaChars) {
        return BootstrapContext.EMPTY;
    }

    @Override
    public List<MemoryAtomHit> searchAtoms(MemoryScope scope, String query, int topK) {
        return List.of();
    }

    @Override
    public Optional<String> readScene(MemoryScope scope, String sceneName) {
        return Optional.empty();
    }

    @Override
    public List<ConversationSnippet> searchHistory(MemoryScope scope, String query, int topK) {
        return List.of();
    }

    @Override
    public void onTurnCompleted(TurnRecord turn) {
        // noop
    }

    @Override
    public SaveAtomResult saveAtom(MemoryScope scope, SaveAtomRequest request) {
        return SaveAtomResult.disabled();
    }

    @Override
    public ClearReport clearUserMemory(String tenantId, String userId) {
        return ClearReport.ZERO;
    }
}
