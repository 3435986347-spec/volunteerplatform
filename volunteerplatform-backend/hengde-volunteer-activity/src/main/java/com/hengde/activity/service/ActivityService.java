package com.hengde.activity.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.hengde.activity.dao.ActivityEnrollmentMapper;
import com.hengde.activity.dao.ActivityMapper;
import com.hengde.activity.dao.ActivitySlotMapper;
import com.hengde.activity.constant.ActivityDisplayStatus;
import com.hengde.activity.constant.ActivityStatus;
import com.hengde.activity.constant.EnrollmentStatus;
import com.hengde.activity.constant.RunStatus;
import com.hengde.activity.constant.ServiceGuarantee;
import com.hengde.activity.dto.ActivityCreateDTO;
import com.hengde.activity.dto.ActivitySlotDTO;
import com.hengde.activity.dto.ActivityUpdateDTO;
import com.hengde.activity.dto.RecurringActivityDTO;
import com.hengde.activity.entity.Activity;
import com.hengde.activity.entity.ActivityEnrollment;
import com.hengde.activity.entity.ActivitySlot;
import com.hengde.activity.vo.ActivityAdminDetailVO;
import com.hengde.activity.vo.ActivityListVO;
import com.hengde.activity.vo.ActivityRegistrantVO;
import com.hengde.activity.vo.ActivitySlotVO;
import com.hengde.activity.vo.ActivityVolunteerDetailVO;
import com.hengde.activity.vo.RecommendActivityVO;
import com.hengde.auth.service.SmsNotifyService;
import com.hengde.auth.service.VolunteerQueryService;
import com.hengde.organization.biz.service.SquadQueryService;
import com.hengde.common.exception.BusinessException;
import com.hengde.common.page.PageQuery;
import com.hengde.common.page.PageResult;
import com.hengde.common.search.SearchItemVO;
import com.hengde.common.sms.SmsNotifyTemplate;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * 活动发布/管理（管理端）。
 *
 * <p>V1 取舍：创建即发布（status=1），不做草稿流程；编号 serial_no 发布时取 id（自增、唯一递增，
 * 零竞态，暂不引 Redisson）；时间段全量替换；已结束/已取消不可改。</p>
 *
 * @author hengde
 */
@Slf4j
@Service
public class ActivityService {

    /**
     * 取消原因的长度上限：它原样进「活动已取消」短信的正文。
     *
     * <p>取 100 不是精确算过分段边界，而是要有个界——中文短信一条 70 字、拼接后每条 67 字，
     * 加上模板固定文案与活动名，100 字的原因已经会让整批短信变成多条计费。</p>
     */
    private static final int MAX_CANCEL_REASON = 100;

    /** 已发布 */
    private static final int STATUS_PUBLISHED = ActivityStatus.PUBLISHED;
    /** 已结束 */
    private static final int STATUS_FINISHED = ActivityStatus.FINISHED;
    /** 已取消 */
    private static final int STATUS_CANCELLED = ActivityStatus.CANCELLED;
    /** 待审核发布（小程序/志愿者端提交，需后台审核才上线；V19。审核流转见 {@link ActivityReviewService}） */
    private static final int STATUS_PENDING_REVIEW = ActivityStatus.PENDING_REVIEW;
    /** 发布被驳回（V19）。与待审核一道属「审核域」，常规活动列表/详情排除、仅审核侧可见 */
    private static final int STATUS_REJECTED = ActivityStatus.REJECTED;

    /** 现场运行状态：未开始（复制活动重置为此） */
    private static final int RUN_NOT_STARTED = RunStatus.NOT_STARTED;
    /** 现场运行状态：已结束（历史活动直接置此） */
    private static final int RUN_ENDED = RunStatus.ENDED;

    private static final BigDecimal DEFAULT_LEADER_MULTIPLIER = new BigDecimal("1.4");
    private static final BigDecimal DEFAULT_MANAGER_MULTIPLIER = new BigDecimal("1.2");

    /** 周期发布单次批量上限（防失控） */
    private static final int MAX_RECURRING = 60;

    /** 周期规则展开的最大跨度天数（防误填年份导致长循环占线程） */
    private static final long MAX_RECURRING_SPAN_DAYS = 366;

    private ActivityMapper activityMapper;
    private ActivitySlotMapper activitySlotMapper;
    private ActivityEnrollmentMapper activityEnrollmentMapper;
    private VolunteerQueryService volunteerQueryService;
    private SmsNotifyService smsNotifyService;
    private SquadQueryService squadQueryService;
    private com.hengde.organization.exam.service.TempLeaderQueryService tempLeaderQueryService;

    @Autowired
    public void setTempLeaderQueryService(com.hengde.organization.exam.service.TempLeaderQueryService service) {
        this.tempLeaderQueryService = service;
    }

    @Autowired
    public void setSquadQueryService(SquadQueryService squadQueryService) {
        this.squadQueryService = squadQueryService;
    }

    @Autowired
    public void setVolunteerQueryService(VolunteerQueryService volunteerQueryService) {
        this.volunteerQueryService = volunteerQueryService;
    }

    @Autowired
    public void setSmsNotifyService(SmsNotifyService smsNotifyService) {
        this.smsNotifyService = smsNotifyService;
    }

    @Autowired
    public void setActivityMapper(ActivityMapper activityMapper) {
        this.activityMapper = activityMapper;
    }

    @Autowired
    public void setActivitySlotMapper(ActivitySlotMapper activitySlotMapper) {
        this.activitySlotMapper = activitySlotMapper;
    }

    @Autowired
    public void setActivityEnrollmentMapper(ActivityEnrollmentMapper activityEnrollmentMapper) {
        this.activityEnrollmentMapper = activityEnrollmentMapper;
    }

    /**
     * 发布活动（创建即发布）。后台 {@code /a} 发布走此路径，直接上线、不进审核队列。
     */
    @Transactional
    public Long publish(ActivityCreateDTO dto, Long adminId) {
        return publishOne(dto, adminId, STATUS_PUBLISHED, false);
    }

    /**
     * 提交活动待审核发布（V19）：小程序（志愿者端）管理团队提交的活动落 {@code status=待审核}，
     * <b>不</b>对志愿者端可见（{@code listForVolunteer}/{@code detailForVolunteer} 仅放已发布），
     * 须经后台 {@code activity:publish-audit} 审核通过才上线。{@code createBy} 记提交的志愿者 id。
     */
    @Transactional
    public Long submitForReview(ActivityCreateDTO dto, Long volunteerId) {
        validateVolunteerPublish(dto);
        return publishOne(dto, volunteerId, STATUS_PENDING_REVIEW, false);
    }

    /**
     * 志愿者（管理团队）端提交活动的额外必填校验（仅 {@link #submitForReview} 走，<b>后台 {@code /a} 直发不校验</b>，
     * 保留管理端 override）。前端 publish 页对这些字段已加粉色 {@code *} 并拦截，这里是接口层兜底，防绕过前端直发空值。
     *
     * <p>必填集对齐需求文档「活动发布·必填项」：封面图(活动照片)、活动地点、活动要求、积分、需求人数。
     * 活动名称/起止时间/时间段/项目名称已由 Bean Validation（{@code @NotBlank}/{@code @NotNull}）覆盖，此处不重复。
     * 截止报名/报名审核/参加门槛等「不填默认」项不强制。</p>
     */
    private void validateVolunteerPublish(ActivityCreateDTO dto) {
        if (!StringUtils.hasText(dto.getCoverImageUrl())) {
            throw new BusinessException("请上传活动封面图");
        }
        if (!StringUtils.hasText(dto.getLocation())) {
            throw new BusinessException("活动地点不能为空");
        }
        if (!StringUtils.hasText(dto.getRequirement())) {
            throw new BusinessException("活动要求不能为空");
        }
        if (dto.getPointsBase() == null) {
            throw new BusinessException("积分不能为空");
        }
        // 显式校验时间段：service 边界兜底。HTTP 入口虽有 @NotEmpty/@Valid，但防内部直调传 null/[]/[null] 落到下游 NPE。
        if (dto.getSlots() == null || dto.getSlots().isEmpty()) {
            throw new BusinessException("至少需要一个时间段");
        }
        for (ActivitySlotDTO slot : dto.getSlots()) {
            if (slot == null) {
                throw new BusinessException("时间段不能为空");
            }
            if (slot.getNeedCount() == null || slot.getNeedCount() < 1) {
                throw new BusinessException("需求人数必须大于0");
            }
        }
    }

    /**
     * 历史活动发布（第 3 批·PR3）：补录之前未在系统发布过的已发生活动，作为补录载体。
     *
     * <p>置 {@code is_historical=1}、{@code status=已结束}、{@code run_status=已结束}——志愿者端不可见
     * （{@code detailForVolunteer} 仅放已发布），仅管理端列表可见、供补录引用。其上补录只记时长不发积分。</p>
     */
    @Transactional
    public Long publishHistorical(ActivityCreateDTO dto, Long adminId) {
        return publishOne(dto, adminId, STATUS_FINISHED, true);
    }

    /**
     * 固定日期周期发布：以一份模板按多个目标日批量发布多场活动（第 3 批·PR2）。
     *
     * <p>目标日 = 显式日期 ∪ 周期规则展开，去重排序；空集合或超 {@value #MAX_RECURRING} 场拒绝。
     * 每个目标日按相对锚点日（模板 startTime 的日期）的天数差整体平移模板的全部日期型字段后走
     * {@link #publishOne}（逐场过 {@link #validateDto}、各自分配编号）。整批单事务，全成或全败。</p>
     *
     * @return 新建活动 id（按目标日升序）
     */
    @Transactional
    public List<Long> publishRecurring(RecurringActivityDTO dto, Long adminId) {
        if (dto == null || dto.getTemplate() == null) {
            throw new BusinessException("活动模板不能为空");
        }
        ActivityCreateDTO template = dto.getTemplate();
        if (template.getStartTime() == null || template.getEndTime() == null) {
            throw new BusinessException("活动模板开始/结束时间不能为空");
        }
        if (template.getSlots() == null || template.getSlots().isEmpty()) {
            throw new BusinessException("活动模板至少需要一个时间段");
        }
        List<LocalDate> targetDates = resolveTargetDates(dto);
        LocalDate anchorDate = template.getStartTime().toLocalDate();

        List<Long> ids = new ArrayList<>(targetDates.size());
        for (LocalDate d : targetDates) {
            long dayShift = ChronoUnit.DAYS.between(anchorDate, d);
            ids.add(publishOne(shiftTemplate(template, dayShift), adminId, STATUS_PUBLISHED, false));
        }
        return ids;
    }

    /**
     * 发布单场活动：校验 + 默认值 + 插入 + 编号=自增 id + 时间段。供 publish/publishRecurring/publishHistorical 共用。
     *
     * @param status     发布态（普通发布=已发布；历史活动=已结束）
     * @param historical 是否历史补录活动（true 则置 is_historical=1、run_status=已结束）
     */
    private Long publishOne(ActivityCreateDTO dto, Long adminId, int status, boolean historical) {
        validateDto(dto);

        Activity activity = new Activity();
        BeanUtils.copyProperties(dto, activity, "slots");
        // serviceGuarantees 是 List<String>↔String(CSV)，类型不同 BeanUtils 不拷贝，显式转换
        activity.setServiceGuarantees(ServiceGuarantee.toCsv(dto.getServiceGuarantees()));
        applyDefaults(activity);
        activity.setStatus(status);
        activity.setCreateBy(adminId);
        if (historical) {
            activity.setIsHistorical(1);
            activity.setRunStatus(RUN_ENDED);
        }
        activityMapper.insert(activity);

        // 编号 = 自增 id（唯一递增，零竞态）
        activity.setSerialNo(activity.getId());
        activityMapper.updateById(activity);

        insertSlots(activity.getId(), dto.getSlots());
        return activity.getId();
    }

    /** 解析周期发布目标日集合：显式日期 ∪ 规则展开，去重排序 + 非空/跨度/上限校验。 */
    private List<LocalDate> resolveTargetDates(RecurringActivityDTO dto) {
        TreeSet<LocalDate> set = new TreeSet<>();
        if (dto.getDates() != null) {
            for (LocalDate d : dto.getDates()) {
                if (d == null) {
                    throw new BusinessException("发布日期不能为空");
                }
                set.add(d);
            }
            if (set.size() > MAX_RECURRING) {
                throw new BusinessException("批量发布场次过多（上限 " + MAX_RECURRING + " 场）");
            }
        }
        boolean hasRule = dto.getRecurStart() != null || dto.getRecurEnd() != null
                || (dto.getWeekdays() != null && !dto.getWeekdays().isEmpty());
        if (hasRule) {
            if (dto.getRecurStart() == null || dto.getRecurEnd() == null
                    || dto.getWeekdays() == null || dto.getWeekdays().isEmpty()) {
                throw new BusinessException("周期规则需同时提供起始日期、结束日期与星期几");
            }
            if (dto.getRecurEnd().isBefore(dto.getRecurStart())) {
                throw new BusinessException("周期结束日期不能早于起始日期");
            }
            if (ChronoUnit.DAYS.between(dto.getRecurStart(), dto.getRecurEnd()) > MAX_RECURRING_SPAN_DAYS) {
                throw new BusinessException("周期跨度过大（上限 " + MAX_RECURRING_SPAN_DAYS + " 天）");
            }
            for (Integer w : dto.getWeekdays()) {
                if (w == null || w < 1 || w > 7) {
                    throw new BusinessException("星期几取值 1~7（1周一…7周日）");
                }
            }
            Set<Integer> wd = new HashSet<>(dto.getWeekdays());
            for (LocalDate d = dto.getRecurStart(); !d.isAfter(dto.getRecurEnd()); d = d.plusDays(1)) {
                if (wd.contains(d.getDayOfWeek().getValue())) {
                    set.add(d);
                    if (set.size() > MAX_RECURRING) {
                        throw new BusinessException("批量发布场次过多（上限 " + MAX_RECURRING + " 场）");
                    }
                }
            }
        }
        if (set.isEmpty()) {
            throw new BusinessException("未解析到任何发布日期（请提供显式日期或完整周期规则）");
        }
        return new ArrayList<>(set);
    }

    /** 克隆模板并把全部日期型字段（含各时间段）平移 dayShift 天，时刻不变（中国无 DST）。 */
    private ActivityCreateDTO shiftTemplate(ActivityCreateDTO template, long dayShift) {
        ActivityCreateDTO c = new ActivityCreateDTO();
        BeanUtils.copyProperties(template, c);   // LocalDateTime 不可变；slots 为共享引用，下方整体覆盖
        c.setStartTime(shiftDays(template.getStartTime(), dayShift));
        c.setEndTime(shiftDays(template.getEndTime(), dayShift));
        c.setEnrollDeadline(shiftDays(template.getEnrollDeadline(), dayShift));
        c.setCancelDeadline(shiftDays(template.getCancelDeadline(), dayShift));
        c.setEnrollOpenManager(shiftDays(template.getEnrollOpenManager(), dayShift));
        c.setEnrollOpenLeader(shiftDays(template.getEnrollOpenLeader(), dayShift));
        c.setEnrollOpenVolunteer(shiftDays(template.getEnrollOpenVolunteer(), dayShift));

        List<ActivitySlotDTO> slots = new ArrayList<>();
        for (ActivitySlotDTO s : template.getSlots()) {
            ActivitySlotDTO ns = new ActivitySlotDTO();
            BeanUtils.copyProperties(s, ns);
            ns.setStartTime(shiftDays(s.getStartTime(), dayShift));
            ns.setEndTime(shiftDays(s.getEndTime(), dayShift));
            slots.add(ns);
        }
        c.setSlots(slots);
        return c;
    }

    private LocalDateTime shiftDays(LocalDateTime t, long dayShift) {
        return t == null ? null : t.plusDays(dayShift);
    }

    /**
     * 修改活动（全量更新 + 时间段全量替换）。
     */
    @Transactional
    public void update(Long id, ActivityUpdateDTO dto) {
        Activity activity = activityMapper.lockActivity(id);
        if (activity == null || isUnderReview(activity)) {
            // 审核域（待审核/驳回）活动不在常规管理面可达，按 id 也不允许常规修改——避免绕开审核边界
            throw new BusinessException("活动不存在");
        }
        if (Integer.valueOf(STATUS_FINISHED).equals(activity.getStatus())
                || Integer.valueOf(STATUS_CANCELLED).equals(activity.getStatus())) {
            throw new BusinessException("已结束或已取消的活动不可修改");
        }
        // 时间段全量替换会让已有报名的 slot_id 失效（详情/审核/导出断链），故有报名记录时禁止修改。
        // 待报名模块落地后改为「按 slot id 增改删 + 仅删无报名的 slot」。
        if (activityMapper.hasAttendanceOrPendingBackfill(id)) {
            throw new BusinessException("已有考勤或待审核补录，不能删除或重建场次");
        }
        if (hasEnrollment(id)) {
            throw new BusinessException("该活动已有报名记录，暂不支持修改（含时间段）");
        }
        validateDto(dto);

        BeanUtils.copyProperties(dto, activity, "slots");
        // 服务保障 null=保留原值（后台编辑不传该字段时不清空小程序所选），传 []=显式清空、具体值=覆盖
        boolean clearGuarantees = false;
        if (dto.getServiceGuarantees() != null) {
            activity.setServiceGuarantees(ServiceGuarantee.toCsv(dto.getServiceGuarantees()));
            clearGuarantees = activity.getServiceGuarantees() == null; // 传 [] 或全非法 key → 需清成 null
        }
        applyDefaults(activity);
        activityMapper.updateById(activity);
        // 报名范围从「指定分队」改回「全平台」时 targetSquadId 是 null，updateById 会跳过它、库里留着旧分队——显式写

        activityMapper.update(null, Wrappers.<Activity>lambdaUpdate()
                .eq(Activity::getId, id)
                .set(Activity::getTargetSquadId, dto.getTargetSquadId())
                .set(Activity::getCancelDeadline, activity.getCancelDeadline()));
        // updateById 默认跳过 null 字段，无法把 serviceGuarantees 清成 null，故清空场景显式 set null
        if (clearGuarantees) {
            activityMapper.update(null, Wrappers.<Activity>lambdaUpdate()
                    .eq(Activity::getId, id)
                    .set(Activity::getServiceGuarantees, null));
        }

        activitySlotMapper.delete(Wrappers.<ActivitySlot>lambdaQuery()
                .eq(ActivitySlot::getActivityId, id));
        insertSlots(id, dto.getSlots());
    }

    /**
     * 删除活动（逻辑删除活动及其时间段）。
     */
    @Transactional
    public void delete(Long id) {
        Activity activity = activityMapper.lockActivity(id);
        if (activity == null || isUnderReview(activity)) {
            // 审核域活动不走常规删除（属审核侧处置范畴），按 id 也拒绝，保持权限边界
            throw new BusinessException("活动不存在");
        }
        if (Integer.valueOf(STATUS_FINISHED).equals(activity.getStatus())) {
            throw new BusinessException("已结束的活动不可删除");
        }
        // 有报名记录则不可直接删（会断报名数据链路），应改为取消活动
        if (activityMapper.hasAttendanceOrPendingBackfill(id)) {
            throw new BusinessException("已有考勤或待审核补录，不能删除或重建场次");
        }
        if (hasEnrollment(id)) {
            throw new BusinessException("该活动已有报名记录，不可删除，请改为取消活动");
        }
        activityMapper.deleteById(id);
        activitySlotMapper.delete(Wrappers.<ActivitySlot>lambdaQuery()
                .eq(ActivitySlot::getActivityId, id));
    }

    /**
     * 取消活动：保留报名、时间段与考勤链路，仅将活动置为已取消。
     *
     * <p>取消后给<b>全部有效报名者</b>（待审核 + 已通过）发一条短信。已取消/已拒绝的报名不发——
     * 他们本来就不打算来。通知在事务提交后才真正发出（见 {@code SmsNotifyService}）。</p>
     *
     * @param reason 取消原因，进短信正文。<b>可空</b>：现有后台按钮没有这个输入框，
     *               留空时正文回落到「详情请咨询活动联系人」而不是一个空洞。
     *               建议后台补上必填的原因输入——几百人收到「原因：」空着的短信只会引来更多询问。
     *               <b>有长度上限</b>（{@link #MAX_CANCEL_REASON} 字）：它会原样进短信，
     *               一条几百字的原因会让整批取消短信按长短信计费、甚至被服务商整批拒收，
     *               而那时只剩一行 ERROR。控制器侧是裸 {@code @RequestParam}（本类没开
     *               方法级校验），故这道闸门只能落在 service，与拒绝原因等处的兜底同一口径
     */
    @Transactional
    public void cancel(Long id, String reason) {
        if (reason != null && reason.length() > MAX_CANCEL_REASON) {
            throw new BusinessException("取消原因不超过 " + MAX_CANCEL_REASON + " 字");
        }
        Activity activity = activityMapper.lockActivity(id);
        if (activity == null || isUnderReview(activity)) {
            throw new BusinessException("活动不存在");
        }
        if (Integer.valueOf(STATUS_FINISHED).equals(activity.getStatus())) {
            throw new BusinessException("已结束的活动不可取消");
        }
        if (Integer.valueOf(STATUS_CANCELLED).equals(activity.getStatus())) {
            throw new BusinessException("活动已取消");
        }
        activityMapper.update(null, Wrappers.<Activity>lambdaUpdate()
                .eq(Activity::getId, id)
                .set(Activity::getStatus, STATUS_CANCELLED)
                .set(Activity::getUpdateTime, LocalDateTime.now()));
        notifyCancelled(activity, reason);
    }

    /**
     * 通知有效报名者活动已取消。
     *
     * <p><b>为什么按志愿者去重</b>：一个人可能报了同一活动的多个场次（slot 制），
     * 逐行发会让他一次收到三四条内容完全相同的短信。</p>
     *
     * <p>失败只记日志：活动已经取消了，这是既成事实，不能因为短信没发出去而回滚——
     * 那会让活动看起来还在，比少一条通知糟得多。</p>
     */
    private void notifyCancelled(Activity activity, String reason) {
        try {
            List<ActivityEnrollment> rows = activityEnrollmentMapper.selectList(
                    Wrappers.<ActivityEnrollment>lambdaQuery()
                            .select(ActivityEnrollment::getVolunteerId)
                            .eq(ActivityEnrollment::getActivityId, activity.getId())
                            .in(ActivityEnrollment::getStatus,
                                    EnrollmentStatus.PENDING, EnrollmentStatus.APPROVED));
            Set<Long> volunteerIds = rows.stream()
                    .map(ActivityEnrollment::getVolunteerId)
                    .filter(Objects::nonNull)
                    .collect(Collectors.toCollection(LinkedHashSet::new));
            if (volunteerIds.isEmpty()) {
                return;
            }
            String text = StringUtils.hasText(reason) ? reason : "详情请咨询活动联系人";
            smsNotifyService.notifyVolunteers(volunteerIds, SmsNotifyTemplate.ACTIVITY_CANCELLED,
                    SmsNotifyTemplate.ACTIVITY_CANCELLED.params(activity.getTitle(), text));
        } catch (Exception ex) {
            log.error("[SMS-NOTIFY] 活动取消通知失败 activityId={}", activity.getId(), ex);
        }
    }

    /** 该活动是否存在报名记录（任意状态，含已取消/已拒绝——它们仍引用 slot 且出现在报名列表/导出）。 */
    private boolean hasEnrollment(Long activityId) {
        Long count = activityEnrollmentMapper.selectCount(Wrappers.<ActivityEnrollment>lambdaQuery()
                .eq(ActivityEnrollment::getActivityId, activityId));
        return count != null && count > 0;
    }

    /**
     * 复制活动：深拷贝活动 + 时间段为一条新的已发布活动，分配新编号，标题加「（复制）」。
     */
    @Transactional
    public Long copy(Long id, Long adminId) {
        Activity src = activityMapper.selectById(id);
        if (src == null || isUnderReview(src)) {
            // 关键边界：禁止复制待审核/驳回活动——否则有 activity:publish 者只要知道 id 就能复制成 status=1
            // 直接上线、绕开审核队列。审核域活动只能经 publish-approve/reject 处置。
            throw new BusinessException("活动不存在");
        }
        if (Integer.valueOf(STATUS_CANCELLED).equals(src.getStatus())) {
            throw new BusinessException("已取消的活动不可复制");
        }
        Activity copy = new Activity();
        BeanUtils.copyProperties(src, copy);
        copy.setId(null);
        copy.setSerialNo(null);
        copy.setCreateTime(null);
        copy.setUpdateTime(null);
        copy.setIsDeleted(null);
        copy.setStatus(STATUS_PUBLISHED);
        copy.setCreateBy(adminId);
        copy.setTitle(src.getTitle() + "（复制）");
        // 复制源若为驳回/已审核活动，不继承其发布审核留痕（V19）——新活动直接发布、无审核历史
        copy.setPublishRejectReason(null);
        copy.setPublishReviewBy(null);
        copy.setPublishReviewTime(null);
        // 复制 = 全新「普通已发布活动」：源活动若已开始/结束/历史/有总结，这些运行态字段不得带入副本，
        // 否则副本会是「已发布但 run_status=已结束/带旧总结/被标历史」的坏活动（负责人无法再开始、grantPoints 被拒）。
        copy.setRunStatus(RUN_NOT_STARTED);
        copy.setActualStartTime(null);
        copy.setActualEndTime(null);
        copy.setSummaryText(null);
        copy.setSummaryImages(null);
        copy.setSummaryBy(null);
        copy.setSummaryTime(null);
        copy.setIsHistorical(0);
        // 名单公示是「组织部确认了这一场的名单」，副本还没有报名，不继承
        copy.setRosterPublishTime(null);
        copy.setRosterPublishBy(null);
        activityMapper.insert(copy);
        copy.setSerialNo(copy.getId());
        activityMapper.updateById(copy);

        List<ActivitySlot> srcSlots = activitySlotMapper.selectList(Wrappers.<ActivitySlot>lambdaQuery()
                .eq(ActivitySlot::getActivityId, id));
        for (ActivitySlot s : srcSlots) {
            ActivitySlot ns = new ActivitySlot();
            BeanUtils.copyProperties(s, ns);
            ns.setId(null);
            ns.setCreateTime(null);
            ns.setUpdateTime(null);
            ns.setIsDeleted(null);
            ns.setActivityId(copy.getId());
            activitySlotMapper.insert(ns);
        }
        return copy.getId();
    }

    /**
     * 志愿者端「推荐活动」列表：仅已发布，<b>有名额优先、否则按最新活动时间</b>排序，
     * 并带出报名人数(enrolledCount)与有名额标记(hasQuota)。排序与名额计算在 DB 层完成
     * （{@link ActivityMapper#selectRecommendPage}），保证跨分页正确。
     */
    public PageResult<RecommendActivityVO> listForVolunteer(PageQuery query, String keyword) {
        Page<RecommendActivityVO> page = query.toPage();
        activityMapper.selectRecommendPage(page, StringUtils.hasText(keyword) ? keyword : null);
        LocalDateTime now = LocalDateTime.now();
        for (RecommendActivityVO vo : page.getRecords()) {
            // 卡片徽标按实时窗口派生（未开放/报名中/报名截止/活动中/已结束），而非恒为 1 的发布态 status
            vo.setDisplayStatus(ActivityDisplayStatus.derive(now, vo.getStartTime(), vo.getEndTime(),
                    vo.getEnrollOpenVolunteer(), vo.getEnrollDeadline(), vo.getRunStatus()));
        }
        return PageResult.of(page.getRecords(), page.getTotal(), page.getCurrent(), page.getSize());
    }

    /** 全局搜索：已发布活动按标题匹配的命中总数（供 api 聚合层算精确分页 total）。 */
    public long countSearch(String keyword) {
        if (!StringUtils.hasText(keyword)) {
            return 0;
        }
        Long c = activityMapper.selectCount(Wrappers.<Activity>lambdaQuery()
                .eq(Activity::getStatus, STATUS_PUBLISHED)
                .like(Activity::getTitle, keyword));
        return c == null ? 0 : c;
    }

    /** 全局搜索：已发布活动按标题匹配，取 [offset, offset+limit) 窗口（供 api 聚合层跨领域分页）。 */
    public List<SearchItemVO> search(String keyword, int offset, int limit) {
        if (!StringUtils.hasText(keyword) || limit <= 0) {
            return List.of();
        }
        List<Activity> list = activityMapper.selectList(Wrappers.<Activity>lambdaQuery()
                .eq(Activity::getStatus, STATUS_PUBLISHED)
                .like(Activity::getTitle, keyword)
                .orderByDesc(Activity::getId)
                .last("limit " + offset + "," + limit));
        return list.stream()
                .map(a -> new SearchItemVO("activity", a.getId(), a.getTitle(), null, a.getCoverImageUrl()))
                .toList();
    }

    /**
     * 管理端活动列表：可选状态筛选 + 标题关键词，按创建时间倒序。
     */
    public PageResult<ActivityListVO> listForAdmin(PageQuery query, String keyword, Integer status) {
        Page<Activity> page = query.toPage();
        // 常规活动管理菜单（activity:menu）排除「审核域」活动（待审核 4/驳回 5）——它们只在审核侧
        // （activity:publish-audit 的 pending-reviews / review-detail）可见，避免有 menu 无审核权者越界看到。
        var wrapper = Wrappers.<Activity>lambdaQuery()
                .notIn(Activity::getStatus, STATUS_PENDING_REVIEW, STATUS_REJECTED);
        if (status != null) {
            wrapper.eq(Activity::getStatus, status);
        }
        if (StringUtils.hasText(keyword)) {
            wrapper.like(Activity::getTitle, keyword);
        }
        wrapper.orderByDesc(Activity::getCreateTime);
        activityMapper.selectPage(page, wrapper);
        return toListResult(page);
    }

    /**
     * 管理端活动详情（常规活动 1已发布/2已结束/3已取消，全量字段）。
     *
     * <p>待审核(4)/驳回(5) 不在此暴露——否则仅有 {@code activity:menu} 的人就能看到待审/驳回活动；
     * 审核者看完整详情走 {@link #reviewDetail}（{@code activity:publish-audit}）。</p>
     */
    public ActivityAdminDetailVO detailForAdmin(Long id) {
        Activity activity = activityMapper.selectById(id);
        if (activity == null || isUnderReview(activity)) {
            throw new BusinessException("活动不存在");
        }
        return toAdminDetailVO(activity);
    }

    /**
     * 活动发布审核详情（仅待审核 4/驳回 5）：供审核者（{@code activity:publish-audit}）看完整字段决定
     * 通过/驳回，无需额外配 {@code activity:menu}。
     */
    public ActivityAdminDetailVO reviewDetail(Long id) {
        Activity activity = activityMapper.selectById(id);
        if (activity == null) {
            throw new BusinessException("活动不存在");
        }
        if (!isUnderReview(activity)) {
            throw new BusinessException("该活动非待审核/驳回状态，请走常规活动详情");
        }
        return toAdminDetailVO(activity);
    }

    /** 是否处于「审核域」状态（待审核发布 4 或 发布被驳回 5）。统一口径见 {@link ActivityStatus#isUnderReview}。 */
    private boolean isUnderReview(Activity activity) {
        return ActivityStatus.isUnderReview(activity.getStatus());
    }

    private ActivityAdminDetailVO toAdminDetailVO(Activity activity) {
        ActivityAdminDetailVO vo = new ActivityAdminDetailVO();
        BeanUtils.copyProperties(activity, vo);
        vo.setSlots(loadSlotVOs(activity.getId()));
        vo.setServiceGuarantees(ServiceGuarantee.fromCsv(activity.getServiceGuarantees()));
        vo.setTargetSquadName(squadName(activity.getTargetSquadId()));
        return vo;
    }

    private String squadName(Long squadId) {
        return squadId == null ? null : squadQueryService.listNamesByIds(List.of(squadId)).get(squadId);
    }

    /**
     * 志愿者端活动详情（带查看者）：在 {@link #detailForVolunteer(Long)} 之上填 {@code enrolled} 与
     * {@code enrolledSlotIds}——这位志愿者在本活动报了哪些场次（待审核或已通过）。
     */
    public ActivityVolunteerDetailVO detailForVolunteer(Long id, Long viewerId) {
        return detailForVolunteer(id, viewerId, true);
    }

    /** 报名、名单和现场管理也会读取详情补字段，只有打开志愿者详情页计浏览量。 */
    public ActivityVolunteerDetailVO detailForVolunteer(Long id, Long viewerId, boolean countView) {
        ActivityVolunteerDetailVO vo = detailForVolunteer(id);
        List<Long> enrolledSlotIds = viewerId == null ? List.of()
                : activityEnrollmentMapper.selectList(Wrappers.<ActivityEnrollment>lambdaQuery()
                        .select(ActivityEnrollment::getSlotId)
                        .eq(ActivityEnrollment::getActivityId, id)
                        .eq(ActivityEnrollment::getVolunteerId, viewerId)
                        .in(ActivityEnrollment::getStatus, EnrollmentStatus.PENDING, EnrollmentStatus.APPROVED))
                .stream().map(ActivityEnrollment::getSlotId).toList();
        vo.setEnrolled(!enrolledSlotIds.isEmpty());
        vo.setEnrolledSlotIds(enrolledSlotIds);
        LocalDateTime open = vo.getEnrollOpenVolunteer();
        if (viewerId != null && open != null) {
            if (vo.getEnrollOpenManager() != null && vo.getEnrollOpenManager().isBefore(open)
                    && volunteerQueryService.filterManagers(List.of(viewerId)).contains(viewerId)) open = vo.getEnrollOpenManager();
            if (vo.getEnrollOpenLeader() != null && vo.getEnrollOpenLeader().isBefore(open)
                    && tempLeaderQueryService.filterTempLeaders(List.of(viewerId)).contains(viewerId)) open = vo.getEnrollOpenLeader();
        }
        vo.setViewerEnrollOpen(open);
        if (countView && viewerId != null) {
            activityMapper.update(null, Wrappers.<Activity>lambdaUpdate()
                    .eq(Activity::getId, id).eq(Activity::getStatus, STATUS_PUBLISHED)
                    .setSql("view_count = view_count + 1"));
        }
        return vo;
    }

    /**
     * 志愿者端活动详情：仅已发布可见（按 id 直达非已发布一律视为不存在）；不含管理字段，{@code enrolled} 留空。
     */
    public ActivityVolunteerDetailVO detailForVolunteer(Long id) {
        Activity activity = activityMapper.selectById(id);
        if (activity == null || !Integer.valueOf(STATUS_PUBLISHED).equals(activity.getStatus())) {
            throw new BusinessException("活动不存在");
        }
        ActivityVolunteerDetailVO vo = new ActivityVolunteerDetailVO();
        BeanUtils.copyProperties(activity, vo);
        vo.setServiceGuarantees(ServiceGuarantee.fromCsv(activity.getServiceGuarantees()));
        vo.setTargetSquadName(squadName(activity.getTargetSquadId()));
        List<ActivitySlotVO> slots = loadSlotVOs(id);
        Map<Long, Long> takenBySlot = activityEnrollmentMapper.takenBySlot(id);
        slots.forEach(s -> s.setEnrolledCount(takenBySlot.getOrDefault(s.getId(), 0L)));
        vo.setSlots(slots);
        // 招募名额：任一时间段不限(need_count=0/空)则整场视为不限、返回 0（前端显示「不限」），与列表 has_quota 口径一致；
        // 否则取各段之和——直接 sum 会把「不限」段当 0 吞掉，[0,5] 误显示为「X/5」。
        // 已报名=各场已占名额加总（XH56），一人报两场算两次，否则会出现「5/10」却已满员。
        // 之前 VO 未暴露这两项致前端只能读到顶层 quota=0、显示「X/0」。
        boolean unlimited = slots.stream().anyMatch(s -> s.getNeedCount() == null || s.getNeedCount() == 0);
        vo.setNeedCount(unlimited ? 0 : slots.stream().mapToInt(ActivitySlotVO::getNeedCount).sum());
        vo.setEnrolledCount(takenBySlot.values().stream().mapToLong(Long::longValue).sum());
        vo.setRegistrants(loadRegistrants(id));
        return vo;
    }

    /**
     * 报名详情预览：活跃报名（status 0/1）去重志愿者、按报名时间正序，露<b>完整姓名</b>+报名时间
     * （2026-06-27 用户要求由「仅姓氏」改为完整姓名；仍只取姓名列、不解密手机号）。
     */
    private List<ActivityRegistrantVO> loadRegistrants(Long activityId) {
        List<ActivityEnrollment> rows = activityEnrollmentMapper.selectList(Wrappers.<ActivityEnrollment>lambdaQuery()
                .eq(ActivityEnrollment::getActivityId, activityId)
                .in(ActivityEnrollment::getStatus, EnrollmentStatus.PENDING, EnrollmentStatus.APPROVED)
                .orderByAsc(ActivityEnrollment::getEnrollTime));
        // 去重志愿者（一人报多个 slot 只显示一行），保留最早一条报名
        LinkedHashMap<Long, ActivityEnrollment> firstByVolunteer = new LinkedHashMap<>();
        for (ActivityEnrollment e : rows) {
            firstByVolunteer.putIfAbsent(e.getVolunteerId(), e);
        }
        if (firstByVolunteer.isEmpty()) {
            return List.of();
        }
        Map<Long, String> nameById = volunteerQueryService.listNamesByIds(firstByVolunteer.keySet());
        List<ActivityRegistrantVO> list = new ArrayList<>(firstByVolunteer.size());
        for (ActivityEnrollment e : firstByVolunteer.values()) {
            ActivityRegistrantVO r = new ActivityRegistrantVO();
            String name = nameById.get(e.getVolunteerId());
            r.setName(name != null && !name.isEmpty() ? name : "志愿者");
            r.setEnrollTime(e.getEnrollTime());
            list.add(r);
        }
        return list;
    }

    private List<ActivitySlotVO> loadSlotVOs(Long activityId) {
        List<ActivitySlot> slots = activitySlotMapper.selectList(Wrappers.<ActivitySlot>lambdaQuery()
                .eq(ActivitySlot::getActivityId, activityId)
                .orderByAsc(ActivitySlot::getStartTime));
        return slots.stream().map(this::toSlotVO).toList();
    }

    private PageResult<ActivityListVO> toListResult(Page<Activity> page) {
        List<ActivityListVO> records = page.getRecords().stream().map(a -> {
            ActivityListVO vo = new ActivityListVO();
            BeanUtils.copyProperties(a, vo);
            return vo;
        }).toList();
        return PageResult.of(records, page.getTotal(), page.getCurrent(), page.getSize());
    }

    private ActivitySlotVO toSlotVO(ActivitySlot slot) {
        ActivitySlotVO vo = new ActivitySlotVO();
        BeanUtils.copyProperties(slot, vo);
        return vo;
    }

    private void insertSlots(Long activityId, List<ActivitySlotDTO> slots) {
        for (ActivitySlotDTO dto : slots) {
            ActivitySlot slot = new ActivitySlot();
            BeanUtils.copyProperties(dto, slot);
            slot.setActivityId(activityId);
            if (slot.getNeedCount() == null) {
                slot.setNeedCount(0);
            }
            activitySlotMapper.insert(slot);
        }
    }

    private void applyDefaults(Activity activity) {
        if (activity.getEnrollDeadline() == null) {
            // 留空＝报名持续到活动结束（发布者可显式填更早的截止）；与取消截止同口径
            activity.setEnrollDeadline(activity.getEndTime());
        }
        if (activity.getCancelDeadline() == null) {
            activity.setCancelDeadline(activity.getEndTime());
        }
        if (activity.getLeaderMultiplier() == null) {
            activity.setLeaderMultiplier(DEFAULT_LEADER_MULTIPLIER);
        }
        if (activity.getManagerMultiplier() == null) {
            activity.setManagerMultiplier(DEFAULT_MANAGER_MULTIPLIER);
        }
        if (activity.getPointsBase() == null) {
            activity.setPointsBase(0);
        }
        if (activity.getNeedAudit() == null) {
            activity.setNeedAudit(0);
        }
        if (activity.getEnrollScope() == null) {
            activity.setEnrollScope(0);
        }
        if (activity.getRequireMinJoinCount() == null) {
            activity.setRequireMinJoinCount(0);
        }
        if (activity.getMinProjects() == null) {
            activity.setMinProjects(0);
        }
        if (activity.getNoticeCountdownSec() == null) {
            activity.setNoticeCountdownSec(0);
        }
        // 有坐标才有意义设半径；半径不填默认 500m（与 DB 默认一致，显式落值便于管理端回显）
        if (activity.getCheckInRadiusM() == null) {
            activity.setCheckInRadiusM(500);
        }
    }

    /** 入参业务校验：时间合法性 + 报名/取消截止 + 跨字段边界（Bean Validation 管不到的部分）。 */
    private void validateDto(ActivityCreateDTO dto) {
        LocalDateTime start = dto.getStartTime();
        LocalDateTime end = dto.getEndTime();
        if (!start.isBefore(end)) {
            throw new BusinessException("活动开始时间必须早于结束时间");
        }
        // 指定分队报名（V4 活动补全批）：限定单个启用中的分队；全平台报名填了分队报错而不是静默丢掉——
        // 静默丢掉最糟：发布的人以为限定了，实际全平台都能报。
        if (Integer.valueOf(1).equals(dto.getEnrollScope())) {
            if (dto.getTargetSquadId() == null) {
                throw new BusinessException("指定分队报名请选择分队");
            }
            if (squadQueryService.findEnabledName(dto.getTargetSquadId()) == null) {
                throw new BusinessException("所选分队不存在或已停用");
            }
        } else if (dto.getTargetSquadId() != null) {
            throw new BusinessException("全平台报名不需要指定分队（要限定分队请把报名范围改为指定分队）");
        }
        // GPS 签到坐标：经纬度须同时提供或同时留空（留空=本活动不启用 GPS 签到）
        if ((dto.getLat() == null) != (dto.getLng() == null)) {
            throw new BusinessException("签到坐标经纬度必须同时填写");
        }
        if (dto.getEnrollDeadline() != null && dto.getEnrollDeadline().isAfter(end)) {
            throw new BusinessException("报名截止时间不能晚于活动结束时间");
        }
        if (dto.getCancelDeadline() != null && dto.getCancelDeadline().isAfter(end)) {
            throw new BusinessException("取消报名截止时间不能晚于活动结束时间");
        }
        if (dto.getRequireMinAge() != null && dto.getRequireMaxAge() != null
                && dto.getRequireMinAge() > dto.getRequireMaxAge()) {
            throw new BusinessException("最小年龄不能大于最大年龄");
        }
        if (dto.getRequireMinGrade() != null && dto.getRequireMaxGrade() != null
                && dto.getRequireMinGrade() > dto.getRequireMaxGrade()) {
            throw new BusinessException("最低年级不能高于最高年级");
        }
        if (dto.getMinProjects() != null && dto.getMaxProjects() != null
                && dto.getMinProjects() > dto.getMaxProjects()) {
            throw new BusinessException("最少报名项目数不能大于最多报名项目数");
        }
        for (ActivitySlotDTO slot : dto.getSlots()) {
            if (!slot.getStartTime().isBefore(slot.getEndTime())) {
                throw new BusinessException("时间段「" + slot.getProjectName() + "」开始时间必须早于结束时间");
            }
            if (slot.getStartTime().isBefore(start) || slot.getEndTime().isAfter(end)) {
                throw new BusinessException("时间段「" + slot.getProjectName() + "」必须落在活动整体时间范围内");
            }
        }
    }
}
