package com.hengde.activity.controller;

import cn.dev33.satoken.stp.StpUtil;
import com.hengde.activity.dto.ActivitySummaryDTO;
import com.hengde.activity.dto.BulkCheckOutDTO;
import com.hengde.activity.dto.LeaderActivityReviewDTO;
import com.hengde.activity.dto.LeaderEvaluationDTO;
import com.hengde.activity.dto.MarkAttendanceDTO;
import com.hengde.activity.dto.ViolationDTO;
import com.hengde.activity.service.ActivityLeaderService;
import com.hengde.activity.service.AttendanceService;
import com.hengde.activity.vo.ManagedActivityDetailVO;
import com.hengde.activity.vo.ManagedActivityVO;
import com.hengde.activity.vo.ViolationRecordVO;
import com.hengde.common.result.Result;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 志愿者端-活动现场负责人。仅本活动「志愿者负责人」可操作（逐入口经
 * {@link ActivityLeaderService#requireVolunteerLeader} 校验）；管理团队负责人走 {@code /a/activity} 对应动作。
 *
 * @author hengde
 */
@Tag(name = "志愿者端-活动负责人")
@RestController
@RequestMapping("/v/activity/managed-activities")
public class ManagedActivityController {

    private AttendanceService attendanceService;
    private ActivityLeaderService activityLeaderService;

    @Autowired
    public void setAttendanceService(AttendanceService attendanceService) {
        this.attendanceService = attendanceService;
    }

    @Autowired
    public void setActivityLeaderService(ActivityLeaderService activityLeaderService) {
        this.activityLeaderService = activityLeaderService;
    }

    @Operation(summary = "我负责的活动场次")
    @GetMapping
    public Result<List<ManagedActivityVO>> myLed() {
        return Result.ok(attendanceService.myLedActivities(StpUtil.getLoginIdAsLong()));
    }

    @Operation(summary = "负责的活动详情（志愿者名单+考勤）")
    @GetMapping("/{id}")
    public Result<ManagedActivityDetailVO> detail(@PathVariable Long id) {
        activityLeaderService.requireVolunteerLeader(id, StpUtil.getLoginIdAsLong());
        return Result.ok(attendanceService.leaderDetail(id));
    }

    @Operation(summary = "活动签到二维码（PNG data URL，负责人展示供志愿者扫码）")
    @GetMapping("/{id}/check-in-qr")
    public Result<String> checkInQr(@PathVariable Long id) {
        activityLeaderService.requireVolunteerLeader(id, StpUtil.getLoginIdAsLong());
        return Result.ok(attendanceService.checkInQrDataUrl(id));
    }

    @Operation(summary = "活动签退二维码（PNG data URL，负责人展示供志愿者扫码签退）")
    @GetMapping("/{id}/check-out-qr")
    public Result<String> checkOutQr(@PathVariable Long id) {
        activityLeaderService.requireVolunteerLeader(id, StpUtil.getLoginIdAsLong());
        return Result.ok(attendanceService.checkOutQrDataUrl(id));
    }

    @Operation(summary = "点击活动开始")
    @PostMapping("/{id}/start")
    public Result<Void> start(@PathVariable Long id) {
        Long vid = StpUtil.getLoginIdAsLong();
        activityLeaderService.requireVolunteerLeader(id, vid);
        attendanceService.startActivity(id, vid);
        return Result.ok();
    }

    @Operation(summary = "点击活动结束")
    @PostMapping("/{id}/finish")
    public Result<Void> finish(@PathVariable Long id) {
        Long vid = StpUtil.getLoginIdAsLong();
        activityLeaderService.requireVolunteerLeader(id, vid);
        attendanceService.finishActivity(id, vid);
        return Result.ok();
    }

    @Operation(summary = "统一签退（指定场次的全部或指定志愿者）")
    @PostMapping("/{id}/check-outs")
    public Result<Integer> checkOut(@PathVariable Long id, @RequestBody @Valid BulkCheckOutDTO dto) {
        // V30 起 slotId 必填（统一签退只针对某一场次），故请求体不再可省。
        // 此前保留 required=false 又直接取 dto.getSlotId()，不带 body 调用会 NPE 成 500。
        Long vid = StpUtil.getLoginIdAsLong();
        activityLeaderService.requireVolunteerLeader(id, vid);
        return Result.ok(attendanceService.bulkCheckOut(id, dto.getSlotId(), dto.getVolunteerIds(), vid));
    }

    @Operation(summary = "标记到位状态（正常/请假/迟到/缺席）")
    @PatchMapping("/{id}/attendances/{volunteerId}")
    public Result<Void> markAttendance(@PathVariable Long id, @PathVariable Long volunteerId,
                                       @RequestBody @Valid MarkAttendanceDTO dto) {
        Long vid = StpUtil.getLoginIdAsLong();
        activityLeaderService.requireVolunteerLeader(id, vid);
        attendanceService.markAttendStatus(id, dto.getSlotId(), volunteerId, dto.getAttendStatus(), vid);
        return Result.ok();
    }

    @Operation(summary = "记录违规")
    @PostMapping("/{id}/attendances/{volunteerId}/violations")
    public Result<Long> recordViolation(@PathVariable Long id, @PathVariable Long volunteerId,
                                        @RequestBody @Valid ViolationDTO dto) {
        Long vid = StpUtil.getLoginIdAsLong();
        activityLeaderService.requireVolunteerLeader(id, vid);
        return Result.ok(attendanceService.recordViolation(id, dto.getSlotId(), volunteerId, dto.getViolationType(),
                dto.getDescription(), vid));
    }

    @Operation(summary = "违规记录明细（名字/记录人/记录明细/记录时间）")
    @GetMapping("/{id}/violations")
    public Result<List<ViolationRecordVO>> violations(@PathVariable Long id) {
        activityLeaderService.requireVolunteerLeader(id, StpUtil.getLoginIdAsLong());
        return Result.ok(attendanceService.violationRecords(id));
    }

    @Operation(summary = "负责人直接评价活动，可同步社区")
    @PostMapping("/{id}/review")
    public Result<Void> review(@PathVariable Long id, @RequestBody @Valid LeaderActivityReviewDTO dto) {
        attendanceService.submitLeaderReview(id, StpUtil.getLoginIdAsLong(), dto);
        return Result.ok();
    }

    @Operation(summary = "负责人评价志愿者")
    @PatchMapping("/{id}/attendances/{volunteerId}/evaluation")
    public Result<Void> evaluate(@PathVariable Long id, @PathVariable Long volunteerId,
                                 @RequestBody @Valid LeaderEvaluationDTO dto) {
        Long vid = StpUtil.getLoginIdAsLong();
        activityLeaderService.requireVolunteerLeader(id, vid);
        attendanceService.leaderEvaluate(id, dto.getSlotId(), volunteerId, dto.getEvaluation(), vid);
        return Result.ok();
    }

    @Operation(summary = "上传活动总结（文字+图片）")
    @PostMapping("/{id}/summary")
    public Result<Void> summary(@PathVariable Long id, @RequestBody @Valid ActivitySummaryDTO dto) {
        Long vid = StpUtil.getLoginIdAsLong();
        activityLeaderService.requireVolunteerLeader(id, vid);
        attendanceService.uploadSummary(id, dto.getSummaryText(), dto.getSummaryImages(), vid);
        return Result.ok();
    }
}
