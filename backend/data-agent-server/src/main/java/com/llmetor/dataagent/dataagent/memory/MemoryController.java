package com.llmetor.dataagent.dataagent.memory;

import com.llmetor.dataagent.auth.HuaxiAuthContext;
import com.llmetor.dataagent.auth.dto.LoginUserVO;
import com.llmetor.dataagent.auth.service.HuaxiAuthService;
import com.llmetor.dataagent.common.R;
import com.llmetor.dataagent.memory.adapter.pgnative.PgMemoryManagementService;
import com.llmetor.dataagent.memory.config.MemoryProperties;
import com.llmetor.dataagent.memory.service.MemoryToggleService;
import com.llmetor.dataagent.memory.spi.ClearReport;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;

/**
 * 长期记忆前端管理与运行期热开关 API（统一挂 /api/memory/**，避免与 SPA 路由 /memory 冲突）。
 */
@RestController
@RequestMapping("/api/memory")
@RequiredArgsConstructor
public class MemoryController {

    private final HuaxiAuthService authService;
    private final ObjectProvider<PgMemoryManagementService> managementProvider;
    private final ObjectProvider<MemoryToggleService> toggleProvider;
    private final ObjectProvider<MemoryProperties> propertiesProvider;

    @GetMapping("/overview")
    public R<PgMemoryManagementService.MemoryOverviewVO> overview() {
        Long userId = requireUserId();
        String tenantId = currentTenantId();
        boolean admin = isAdmin(userId);
        PgMemoryManagementService svc = managementProvider.getIfAvailable();
        if (svc == null) {
            MemoryProperties props = propertiesProvider.getIfAvailable();
            return R.ok(new PgMemoryManagementService.MemoryOverviewVO(
                    false, false, false, false,
                    props == null ? "glm-5.3-flash" : props.getDistillModelCode(),
                    0, 0, 0, 15, null, null));
        }
        return R.ok(svc.getOverview(tenantId, userId.toString(), admin));
    }

    @PutMapping("/toggle/user")
    public R<Map<String, Object>> toggleUser(@RequestParam boolean enabled) {
        Long userId = requireUserId();
        String tenantId = currentTenantId();
        MemoryToggleService toggle = requireToggleService();
        boolean result = toggle.setUserEnabled(tenantId, userId.toString(), enabled, userId.toString());
        return R.ok(Map.of(
                "userEnabled", result,
                "effectiveEnabled", toggle.isEffectiveEnabled(tenantId, userId.toString())));
    }

    @PutMapping("/toggle/global")
    public R<Map<String, Object>> toggleGlobal(@RequestParam boolean enabled) {
        Long userId = requireUserId();
        requireAdmin(userId);
        String tenantId = currentTenantId();
        MemoryToggleService toggle = requireToggleService();
        boolean result = toggle.setGlobalEnabled(tenantId, enabled, userId.toString());
        return R.ok(Map.of(
                "globalEnabled", result,
                "effectiveEnabled", toggle.isEffectiveEnabled(tenantId, userId.toString())));
    }

    @PutMapping("/persona")
    public R<PgMemoryManagementService.PersonaVO> savePersona(@RequestBody SavePersonaRequest req) {
        Long userId = requireUserId();
        PgMemoryManagementService svc = requireManagementService();
        try {
            return R.ok(svc.savePersona(currentTenantId(), userId.toString(), req == null ? "" : req.contentMd()));
        } catch (IllegalArgumentException e) {
            return R.fail(e.getMessage());
        }
    }

    @GetMapping("/scenes")
    public R<List<PgMemoryManagementService.SceneVO>> listScenes(
            @RequestParam(required = false) String agentScope) {
        Long userId = requireUserId();
        PgMemoryManagementService svc = managementProvider.getIfAvailable();
        if (svc == null) {
            return R.ok(List.of());
        }
        return R.ok(svc.listScenes(currentTenantId(), userId.toString(), agentScope));
    }

    @DeleteMapping("/scenes/{id}")
    public R<Boolean> deleteScene(@PathVariable String id) {
        Long userId = requireUserId();
        return R.ok(requireManagementService().deleteScene(currentTenantId(), userId.toString(), id));
    }

    @GetMapping("/atoms")
    public R<List<PgMemoryManagementService.AtomVO>> listAtoms(
            @RequestParam(required = false) String agentScope,
            @RequestParam(required = false) String atomType,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String keyword) {
        Long userId = requireUserId();
        PgMemoryManagementService svc = managementProvider.getIfAvailable();
        if (svc == null) {
            return R.ok(List.of());
        }
        return R.ok(svc.listAtoms(currentTenantId(), userId.toString(), agentScope, atomType, status, keyword));
    }

    @PostMapping("/atoms")
    public R<PgMemoryManagementService.CreateAtomResultVO> createAtom(@RequestBody CreateAtomRequest req) {
        Long userId = requireUserId();
        try {
            return R.ok(requireManagementService().createAtom(
                    currentTenantId(), userId.toString(),
                    req == null ? null : req.agentScope(),
                    req == null ? null : req.atomType(),
                    req == null ? null : req.sceneName(),
                    req == null ? null : req.content(),
                    req == null ? null : req.background(),
                    req == null ? null : req.priority()));
        } catch (IllegalArgumentException e) {
            return R.fail(e.getMessage());
        }
    }

    @PutMapping("/atoms/{id}")
    public R<PgMemoryManagementService.AtomVO> updateAtom(@PathVariable String id,
                                                          @RequestBody UpdateAtomRequest req) {
        Long userId = requireUserId();
        try {
            return R.ok(requireManagementService().updateAtom(
                    currentTenantId(), userId.toString(), id,
                    req == null ? null : req.content(),
                    req == null ? null : req.background(),
                    req == null ? null : req.sceneName(),
                    req == null ? null : req.priority()));
        } catch (IllegalArgumentException e) {
            return R.fail(e.getMessage());
        }
    }

    @DeleteMapping("/atoms/{id}")
    public R<Boolean> deleteAtom(@PathVariable String id) {
        Long userId = requireUserId();
        return R.ok(requireManagementService().deleteAtom(currentTenantId(), userId.toString(), id));
    }

    @DeleteMapping("/clear")
    public R<ClearReport> clearMyMemory() {
        Long userId = requireUserId();
        return R.ok(requireManagementService().clearMyMemory(currentTenantId(), userId.toString()));
    }

    @GetMapping("/op-logs")
    public R<List<PgMemoryManagementService.OpLogVO>> listOpLogs(
            @RequestParam(defaultValue = "false") boolean allUsers,
            @RequestParam(defaultValue = "50") int limit) {
        Long userId = requireUserId();
        if (allUsers) {
            requireAdmin(userId);
        }
        PgMemoryManagementService svc = managementProvider.getIfAvailable();
        if (svc == null) {
            return R.ok(List.of());
        }
        return R.ok(svc.listOpLogs(currentTenantId(), userId.toString(), allUsers, limit));
    }

    @DeleteMapping("/op-logs")
    public R<Integer> clearOpLogs(@RequestParam(defaultValue = "false") boolean allUsers) {
        Long userId = requireUserId();
        if (allUsers) {
            requireAdmin(userId);
        }
        return R.ok(requireManagementService().clearOpLogs(currentTenantId(), userId.toString(), allUsers));
    }

    private Long requireUserId() {
        Long uid = authService.getCurrentUserIdOrNull();
        if (uid == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "未登录");
        }
        return uid;
    }

    private String currentTenantId() {
        Long tid = HuaxiAuthContext.getTenantIdOrNull();
        return tid == null ? "0" : tid.toString();
    }

    private boolean isAdmin(Long userId) {
        try {
            LoginUserVO me = authService.buildLoginUser(userId, null);
            return me != null && me.getRoles() != null
                    && me.getRoles().stream().anyMatch(r -> "admin".equals(r.getCode()) || "super_admin".equals(r.getCode()));
        } catch (Exception e) {
            return false;
        }
    }

    private void requireAdmin(Long userId) {
        if (!isAdmin(userId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "仅管理员可执行该操作");
        }
    }

    private PgMemoryManagementService requireManagementService() {
        PgMemoryManagementService svc = managementProvider.getIfAvailable();
        if (svc == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "长期记忆模块未启用");
        }
        return svc;
    }

    private MemoryToggleService requireToggleService() {
        MemoryToggleService toggle = toggleProvider.getIfAvailable();
        if (toggle == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "长期记忆模块未启用");
        }
        return toggle;
    }

    public record SavePersonaRequest(String contentMd) {
    }

    public record UpdateAtomRequest(String content, String background, String sceneName, Integer priority) {
    }

    public record CreateAtomRequest(String agentScope, String atomType, String sceneName,
                                    String content, String background, Integer priority) {
    }
}
