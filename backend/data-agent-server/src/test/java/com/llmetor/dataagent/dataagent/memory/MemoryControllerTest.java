package com.llmetor.dataagent.dataagent.memory;

import com.llmetor.dataagent.auth.HuaxiAuthContext;
import com.llmetor.dataagent.auth.dto.LoginUserVO;
import com.llmetor.dataagent.auth.dto.RoleSimpleVO;
import com.llmetor.dataagent.auth.service.HuaxiAuthService;
import com.llmetor.dataagent.common.R;
import com.llmetor.dataagent.memory.adapter.pgnative.MemorySchemaInitializer;
import com.llmetor.dataagent.memory.adapter.pgnative.PgMemoryManagementService;
import com.llmetor.dataagent.memory.adapter.pgnative.PgNativeLongTermMemory;
import com.llmetor.dataagent.memory.config.MemoryProperties;
import com.llmetor.dataagent.memory.service.InMemoryBootstrapCache;
import com.llmetor.dataagent.memory.service.MemoryToggleService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MemoryControllerTest {

    private MemoryController controller;
    private HuaxiAuthService authService;
    private PgMemoryManagementService managementService;
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        String dbName = "ctrl_mem_" + UUID.randomUUID().toString().replace("-", "");
        DriverManagerDataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:" + dbName + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
                "sa", "");
        jdbc = new JdbcTemplate(ds);
        MemoryProperties props = new MemoryProperties();
        new MemorySchemaInitializer(ds, props).initSchema();
        InMemoryBootstrapCache cache = new InMemoryBootstrapCache();
        MemoryToggleService toggle = new MemoryToggleService(jdbc, props, cache);
        PgNativeLongTermMemory port = new PgNativeLongTermMemory(jdbc, props, toggle, null, cache, false);
        managementService = new PgMemoryManagementService(jdbc, props, toggle, port, cache, null, false);

        authService = mock(HuaxiAuthService.class);
        controller = new MemoryController(
                authService,
                providerOf(managementService),
                providerOf(toggle),
                providerOf(props));
    }

    @AfterEach
    void tearDown() {
        HuaxiAuthContext.clear();
    }

    @Test
    void overviewToggleCrudAndAdminGuard() {
        // 普通用户登录态
        HuaxiAuthContext.set(100L, 1L, "tok");
        when(authService.getCurrentUserIdOrNull()).thenReturn(100L);
        when(authService.buildLoginUser(100L, null)).thenReturn(userWithRole(100L, "declarant"));

        R<PgMemoryManagementService.MemoryOverviewVO> ov = controller.overview();
        assertEquals(200, ov.getCode());
        assertTrue(ov.getData().effectiveEnabled());
        assertNull(ov.getData().adminStats());

        // 非管理员调全局开关 → 403
        assertThrows(ResponseStatusException.class, () -> controller.toggleGlobal(false));

        // 用户关闭个人记忆开关 → effectiveEnabled=false
        R<Map<String, Object>> userToggle = controller.toggleUser(false);
        assertEquals(false, userToggle.getData().get("effectiveEnabled"));

        // 保存 L3 画像与清空
        R<PgMemoryManagementService.PersonaVO> saved = controller.savePersona(
                new MemoryController.SavePersonaRequest("## 偏好\n- 万元"));
        assertTrue(saved.getData().contentMd().contains("万元"));
        assertEquals(1, controller.clearMyMemory().getData().personaDeleted());

        // 管理员登录态 → 可查全局统计并切换全局开关
        HuaxiAuthContext.set(1L, 1L, "admin-tok");
        when(authService.getCurrentUserIdOrNull()).thenReturn(1L);
        when(authService.buildLoginUser(1L, null)).thenReturn(userWithRole(1L, "super_admin"));

        R<PgMemoryManagementService.MemoryOverviewVO> adminOv = controller.overview();
        assertNotNull(adminOv.getData().adminStats());
        R<Map<String, Object>> globalToggle = controller.toggleGlobal(false);
        assertEquals(false, globalToggle.getData().get("globalEnabled"));
        assertEquals(false, globalToggle.getData().get("effectiveEnabled"));
    }

    @Test
    void opLogsCanBeClearedByOwnerAndAdmin() {
        HuaxiAuthContext.set(100L, 1L, "tok");
        when(authService.getCurrentUserIdOrNull()).thenReturn(100L);
        when(authService.buildLoginUser(100L, null)).thenReturn(userWithRole(100L, "declarant"));

        insertOpLog("1", "100", "l1", "store");
        insertOpLog("1", "200", "l1", "store");

        assertEquals(1, controller.listOpLogs(false, 50).getData().size());
        // 普通用户不能清全员日志
        assertThrows(ResponseStatusException.class, () -> controller.clearOpLogs(true));
        // 清本人日志不影响他人
        assertEquals(1, controller.clearOpLogs(false).getData());
        assertEquals(0, controller.listOpLogs(false, 50).getData().size());

        HuaxiAuthContext.set(1L, 1L, "admin-tok");
        when(authService.getCurrentUserIdOrNull()).thenReturn(1L);
        when(authService.buildLoginUser(1L, null)).thenReturn(userWithRole(1L, "super_admin"));
        assertEquals(1, controller.listOpLogs(true, 50).getData().size());
        assertEquals(1, controller.clearOpLogs(true).getData());
        assertEquals(0, controller.listOpLogs(true, 50).getData().size());
    }

    private void insertOpLog(String tenantId, String userId, String layer, String op) {
        jdbc.update("INSERT INTO agentx_mem_op_log (id, tenant_id, user_id, layer, op, target_id, reason, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                System.nanoTime(), tenantId, userId, layer, op, "target", "test",
                new java.sql.Timestamp(System.currentTimeMillis()));
    }

    private static LoginUserVO userWithRole(long id, String roleCode) {
        LoginUserVO vo = new LoginUserVO();
        vo.setId(id);
        RoleSimpleVO role = new RoleSimpleVO();
        role.setCode(roleCode);
        vo.setRoles(List.of(role));
        return vo;
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> providerOf(T instance) {
        ObjectProvider<T> p = mock(ObjectProvider.class);
        when(p.getIfAvailable()).thenReturn(instance);
        return p;
    }
}
