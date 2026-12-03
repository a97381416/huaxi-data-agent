package com.llmetor.dataagent.dataagent.action.fill;

import com.fasterxml.jackson.databind.JsonNode;
import com.llmetor.dataagent.dataagent.action.RestActionClient;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;

/**
 * 资料填报三要素（项目 → 一级阶段 → 二级子阶段）解析器：
 * <ul>
 *   <li>三要素全唯一命中 → {@link ResolveStep#SKIP_CARD}（跳过定位卡，直达节点卡）；</li>
 *   <li>单项目命中 → {@link ResolveStep#STEP_PHASE} 或 {@link ResolveStep#STEP_SUB_STAGE}；</li>
 *   <li>多项目歧义 → {@link ResolveStep#STEP_PROJECT} 且仅列候选项目。</li>
 * </ul>
 */
@Component
public class FillEntityResolver {

    public enum ResolveStep {
        SKIP_CARD,
        STEP_PROJECT,
        STEP_PHASE,
        STEP_SUB_STAGE
    }

    public record ProjectCandidate(
            String projectId,
            String projectName,
            String projectCode,
            String type,
            int progressPercent,
            boolean locked
    ) {
    }

    public record SubStageCandidate(
            String subStageId,
            String phaseName,
            String phaseCode,
            String majorPhaseId,
            String majorPhaseName,
            int uploadedCount,
            int entryTotal,
            boolean hasDraft,
            boolean locked
    ) {
    }

    public record PhaseCandidate(
            String phaseId,
            String phaseName,
            String phaseCode,
            int uploadedCount,
            int entryTotal,
            boolean locked,
            List<SubStageCandidate> subStages
    ) {
    }

    public record Resolution(
            ResolveStep step,
            ProjectCandidate project,
            PhaseCandidate phase,
            SubStageCandidate subStage,
            List<ProjectCandidate> projectCandidates,
            List<PhaseCandidate> phaseCandidates,
            List<SubStageCandidate> subStageCandidates,
            String hintMessage
    ) {
    }

    private final RestActionClient restActionClient;
    private final FillContextSupport contextSupport;

    public FillEntityResolver(RestActionClient restActionClient, FillContextSupport contextSupport) {
        this.restActionClient = restActionClient;
        this.contextSupport = contextSupport;
    }

    /** 在线解析（从主后端拉取我的项目与阶段树） */
    public Resolution resolve(String projectHint, String phaseHint, String subStageHint,
                              String token, Long tenantId) {
        RestActionClient.ActionResult r = restActionClient.get(
                "/doc/workbench/my-projects", FillContextSupport.query("pageSize", "99"), token, tenantId);
        contextSupport.requireOk(r, "查询我的项目");

        List<ProjectCandidate> projects = new ArrayList<>();
        for (JsonNode p : r.data().path("list")) {
            String pid = p.path("projectId").asText("");
            if (pid.isEmpty()) {
                continue;
            }
            int uploaded = 0;
            int total = 0;
            for (JsonNode ph : p.path("phases")) {
                uploaded += ph.path("uploadedCount").asInt(0);
                total += ph.path("entryTotal").asInt(0);
            }
            int pct = total > 0 ? Math.min(100, Math.round(uploaded * 100f / total)) : 0;
            boolean locked = p.path("locked").asBoolean(false)
                    || (p.has("canFill") && !p.path("canFill").asBoolean(true));
            projects.add(new ProjectCandidate(
                    pid,
                    p.path("projectName").asText(""),
                    p.path("projectCode").asText(""),
                    p.path("type").asText(""),
                    pct,
                    locked));
        }
        return resolveFromData(projectHint, phaseHint, subStageHint, projects,
                projectId -> loadPhaseTree(projectId, token, tenantId));
    }

    private List<PhaseCandidate> loadPhaseTree(String projectId, String token, Long tenantId) {
        RestActionClient.ActionResult detail = restActionClient.get(
                "/doc/project/detail", FillContextSupport.query("projectId", projectId), token, tenantId);
        contextSupport.requireOk(detail, "查询项目阶段树");

        List<PhaseCandidate> phases = new ArrayList<>();
        for (JsonNode major : detail.data().path("majorPhases")) {
            String majorId = major.path("phaseId").asText("");
            String majorName = major.path("phaseName").asText("");
            if (majorId.isEmpty()) {
                continue;
            }
            RestActionClient.ActionResult cr = restActionClient.get(
                    "/doc/project/phase-children",
                    FillContextSupport.query("projectId", projectId, "majorPhaseId", majorId), token, tenantId);
            List<SubStageCandidate> subs = new ArrayList<>();
            if (cr.success()) {
                for (JsonNode sub : cr.data().path("list")) {
                    String subId = sub.path("id").asText("");
                    if (subId.isEmpty()) {
                        continue;
                    }
                    boolean hasDraft = contextSupport.findDraftLedgerId(subId, projectId, token, tenantId) != null;
                    boolean subLocked = sub.path("locked").asBoolean(false)
                            || (sub.has("canFill") && !sub.path("canFill").asBoolean(true));
                    subs.add(new SubStageCandidate(
                            subId,
                            sub.path("name").asText(""),
                            sub.path("code").asText(""),
                            majorId,
                            majorName,
                            sub.path("uploadedCount").asInt(0),
                            sub.path("entryTotal").asInt(0),
                            hasDraft,
                            subLocked));
                }
            }
            boolean majorLocked = major.path("locked").asBoolean(false)
                    || (major.has("canFill") && !major.path("canFill").asBoolean(true));
            phases.add(new PhaseCandidate(
                    majorId,
                    majorName,
                    major.path("phaseCode").asText(""),
                    major.path("uploadedCount").asInt(0),
                    major.path("entryTotal").asInt(0),
                    majorLocked,
                    subs));
        }
        return phases;
    }

    /** 纯内存解析（供单测与在线逻辑共用） */
    public static Resolution resolveFromData(
            String projectHint,
            String phaseHint,
            String subStageHint,
            List<ProjectCandidate> allProjects,
            Function<String, List<PhaseCandidate>> phaseLoader) {

        if (allProjects == null || allProjects.isEmpty()) {
            return new Resolution(ResolveStep.STEP_PROJECT, null, null, null,
                    List.of(), List.of(), List.of(), "您名下暂无进行中的项目");
        }

        // 1. 解析项目
        ProjectCandidate matchedProject = null;
        if (StringUtils.hasText(projectHint)) {
            List<ProjectCandidate> hits = matchProjects(allProjects, projectHint.trim());
            if (hits.size() == 1) {
                matchedProject = hits.get(0);
            } else if (hits.size() > 1) {
                return new Resolution(ResolveStep.STEP_PROJECT, null, null, null,
                        hits, List.of(), List.of(),
                        "项目关键词「" + projectHint.trim() + "」命中多个项目，请确认具体项目");
            } else {
                return new Resolution(ResolveStep.STEP_PROJECT, null, null, null,
                        allProjects, List.of(), List.of(),
                        "未找到「" + projectHint.trim() + "」相关项目，请从以下项目选择");
            }
        } else {
            return new Resolution(ResolveStep.STEP_PROJECT, null, null, null,
                    allProjects, List.of(), List.of(), null);
        }

        // 2. 加载该项目的阶段树
        List<PhaseCandidate> allPhases = phaseLoader.apply(matchedProject.projectId());
        if (allPhases == null) {
            allPhases = List.of();
        }
        List<SubStageCandidate> allSubs = allPhases.stream()
                .flatMap(ph -> ph.subStages().stream())
                .toList();

        String pHint = StringUtils.hasText(phaseHint) ? phaseHint.trim() : null;
        String sHint = StringUtils.hasText(subStageHint) ? subStageHint.trim() : null;

        // 3. 若传了 subStageHint（或 phaseHint 本身直接是子阶段名/编码）优先匹配子阶段
        if (sHint != null) {
            List<PhaseCandidate> scopedPhases = pHint != null ? matchPhases(allPhases, pHint) : allPhases;
            List<SubStageCandidate> scopedSubs = scopedPhases.isEmpty()
                    ? allSubs
                    : scopedPhases.stream().flatMap(ph -> ph.subStages().stream()).toList();
            List<SubStageCandidate> subHits = matchSubStages(scopedSubs, sHint);
            if (subHits.size() == 1) {
                SubStageCandidate sub = subHits.get(0);
                PhaseCandidate parent = findParentPhase(allPhases, sub.majorPhaseId());
                return new Resolution(ResolveStep.SKIP_CARD, matchedProject, parent, sub,
                        List.of(), List.of(), List.of(), null);
            }
            if (subHits.size() > 1) {
                PhaseCandidate singleMajor = scopedPhases.size() == 1 ? scopedPhases.get(0) : null;
                return new Resolution(
                        singleMajor != null ? ResolveStep.STEP_SUB_STAGE : ResolveStep.STEP_PHASE,
                        matchedProject, singleMajor, null,
                        List.of(), singleMajor != null ? List.of() : allPhases, subHits,
                        "子阶段关键词「" + sHint + "」命中多个子阶段，请确认");
            }
            // subStageHint 未命中：若大阶段唯一命中，停在第 3 步列该大阶段下的子阶段
            if (scopedPhases.size() == 1) {
                PhaseCandidate major = scopedPhases.get(0);
                return new Resolution(ResolveStep.STEP_SUB_STAGE, matchedProject, major, null,
                        List.of(), List.of(), major.subStages(),
                        "在「" + major.phaseName() + "」下未找到「" + sHint + "」，请选择子阶段");
            }
            return new Resolution(ResolveStep.STEP_PHASE, matchedProject, null, null,
                    List.of(), allPhases, List.of(),
                    "未找到子阶段「" + sHint + "」，请先选择阶段");
        }

        // 4. 未传 subStageHint，仅传了 phaseHint（可能是大阶段，也可能是用户直接说子阶段名）
        if (pHint != null) {
            List<SubStageCandidate> directSubHits = matchSubStages(allSubs, pHint);
            if (directSubHits.size() == 1) {
                SubStageCandidate sub = directSubHits.get(0);
                PhaseCandidate parent = findParentPhase(allPhases, sub.majorPhaseId());
                return new Resolution(ResolveStep.SKIP_CARD, matchedProject, parent, sub,
                        List.of(), List.of(), List.of(), null);
            }
            List<PhaseCandidate> phaseHits = matchPhases(allPhases, pHint);
            if (phaseHits.size() == 1) {
                PhaseCandidate major = phaseHits.get(0);
                return new Resolution(ResolveStep.STEP_SUB_STAGE, matchedProject, major, null,
                        List.of(), List.of(), major.subStages(), null);
            }
            List<PhaseCandidate> candidates = phaseHits.isEmpty() ? allPhases : phaseHits;
            String hint = phaseHits.isEmpty()
                    ? "未找到阶段「" + pHint + "」，请从以下阶段选择"
                    : "阶段关键词「" + pHint + "」命中多个阶段，请选择";
            return new Resolution(ResolveStep.STEP_PHASE, matchedProject, null, null,
                    List.of(), candidates, List.of(), hint);
        }

        // 5. 仅命中单项目，未传阶段 → 停在 STEP_PHASE
        return new Resolution(ResolveStep.STEP_PHASE, matchedProject, null, null,
                List.of(), allPhases, List.of(), null);
    }

    private static List<ProjectCandidate> matchProjects(List<ProjectCandidate> list, String q) {
        for (ProjectCandidate p : list) {
            if (q.equals(p.projectId()) || q.equals(p.projectCode())) {
                return List.of(p);
            }
        }
        List<ProjectCandidate> exactName = list.stream()
                .filter(p -> q.equals(p.projectName()))
                .toList();
        if (!exactName.isEmpty()) {
            return exactName;
        }
        String kw = q.toLowerCase(Locale.ROOT);
        return list.stream()
                .filter(p -> p.projectName().toLowerCase(Locale.ROOT).contains(kw)
                        || p.projectCode().toLowerCase(Locale.ROOT).contains(kw))
                .toList();
    }

    private static List<PhaseCandidate> matchPhases(List<PhaseCandidate> list, String q) {
        for (PhaseCandidate p : list) {
            if (q.equals(p.phaseId()) || q.equals(p.phaseCode())) {
                return List.of(p);
            }
        }
        List<PhaseCandidate> exactName = list.stream()
                .filter(p -> q.equals(p.phaseName()))
                .toList();
        if (!exactName.isEmpty()) {
            return exactName;
        }
        String kw = q.toLowerCase(Locale.ROOT);
        return list.stream()
                .filter(p -> p.phaseName().toLowerCase(Locale.ROOT).contains(kw))
                .toList();
    }

    private static List<SubStageCandidate> matchSubStages(List<SubStageCandidate> list, String q) {
        for (SubStageCandidate s : list) {
            if (q.equals(s.subStageId()) || q.equals(s.phaseCode())) {
                return List.of(s);
            }
        }
        List<SubStageCandidate> exactName = list.stream()
                .filter(s -> q.equals(s.phaseName()))
                .toList();
        if (!exactName.isEmpty()) {
            return exactName;
        }
        String kw = q.toLowerCase(Locale.ROOT);
        return list.stream()
                .filter(s -> s.phaseName().toLowerCase(Locale.ROOT).contains(kw))
                .toList();
    }

    private static PhaseCandidate findParentPhase(List<PhaseCandidate> phases, String majorId) {
        return phases.stream()
                .filter(p -> majorId != null && majorId.equals(p.phaseId()))
                .findFirst()
                .orElse(null);
    }
}
