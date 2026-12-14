package com.hengde.activity;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.hengde.activity.constant.ActivityStatus;
import com.hengde.activity.dao.ActivityAttendanceMapper;
import com.hengde.activity.dao.ActivityEnrollmentMapper;
import com.hengde.activity.dao.ActivityLeaderMapper;
import com.hengde.activity.dao.ActivityMapper;
import com.hengde.activity.dao.ActivitySlotMapper;
import com.hengde.activity.dto.ProxyEnrollDTO;
import com.hengde.activity.entity.Activity;
import com.hengde.activity.entity.ActivityAttendance;
import com.hengde.activity.entity.ActivityEnrollment;
import com.hengde.activity.entity.ActivityLeader;
import com.hengde.activity.entity.ActivitySlot;
import com.hengde.activity.service.EnrollmentService;
import com.hengde.auth.constant.SanctionScope;
import com.hengde.auth.dao.VolunteerMapper;
import com.hengde.auth.entity.Volunteer;
import com.hengde.auth.entity.VolunteerSanction;
import com.hengde.auth.service.SanctionService;
import com.hengde.common.constant.Gender;
import com.hengde.common.constant.Grade;
import com.hengde.common.exception.BusinessException;
import com.hengde.common.testsupport.RedisTestcontainersConfig;
import com.hengde.common.testsupport.TestcontainersConfig;
import com.hengde.organization.biz.dao.VolunteerGroupMapper;
import com.hengde.organization.biz.dao.VolunteerGroupMemberMapper;
import com.hengde.organization.biz.entity.VolunteerGroup;
import com.hengde.organization.biz.entity.VolunteerGroupMember;
import org.junit.jupiter.api.Test;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 报名/取消校验链与并发锁的集成验证。MySQL + Redis 均由 Testcontainers 起。<b>需本机有 Docker。</b>
 *
 * <p>每个用例用独立的志愿者（唯一 openid）+ 独立活动隔离数据，避免同容器跨方法污染。</p>
 *
 * @author hengde
 */
@SpringBootTest
@Import({TestcontainersConfig.class, RedisTestcontainersConfig.class})
class EnrollmentServiceTest {

    private static final LocalDateTime A_START = LocalDateTime.now().plusDays(7).withNano(0);

    @Autowired
    private EnrollmentService enrollmentService;
    @Autowired
    private ActivityMapper activityMapper;
    @Autowired
    private ActivitySlotMapper activitySlotMapper;
    @Autowired
    private ActivityEnrollmentMapper enrollmentMapper;
    @Autowired
    private VolunteerMapper volunteerMapper;
    @Autowired
    private ActivityAttendanceMapper attendanceMapper;
    @Autowired
    private SanctionService sanctionService;
    @Autowired
    private VolunteerGroupMapper groupMapper;
    @Autowired
    private VolunteerGroupMemberMapper groupMemberMapper;
    @Autowired
    private ActivityLeaderMapper leaderMapper;
    @Autowired
    private RedissonClient redissonClient;

    @Test
    void enroll_noAudit_becomesApproved() {
        Long vid = insertVolunteer(Gender.MALE, LocalDate.now().minusYears(25), Grade.COLLEGE_1);
        Long aid = insertActivity(a -> a.setNeedAudit(0));
        Long slot = insertSlot(aid, A_START, A_START.plusHours(2));

        int n = enrollmentService.enroll(aid, List.of(slot), vid);

        assertEquals(1, n);
        assertEquals(1, latestEnrollment(aid, vid).getStatus(), "need_audit=0 报名即通过");
    }

    @Test
    void enroll_needAudit_becomesPending() {
        Long vid = insertVolunteer(Gender.MALE, LocalDate.now().minusYears(25), Grade.COLLEGE_1);
        Long aid = insertActivity(a -> a.setNeedAudit(1));
        Long slot = insertSlot(aid, A_START, A_START.plusHours(2));

        enrollmentService.enroll(aid, List.of(slot), vid);

        assertEquals(0, latestEnrollment(aid, vid).getStatus(), "need_audit=1 落库为待审核");
    }

    @Test
    void enroll_duplicateActive_rejected() {
        Long vid = insertVolunteer(Gender.MALE, LocalDate.now().minusYears(25), Grade.COLLEGE_1);
        Long aid = insertActivity(a -> a.setNeedAudit(0));
        Long slot = insertSlot(aid, A_START, A_START.plusHours(2));
        enrollmentService.enroll(aid, List.of(slot), vid);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> enrollmentService.enroll(aid, List.of(slot), vid));
        assertEquals("您已报名该场次", ex.getMessage());
    }

    @Test
    void enroll_afterCancel_allowed() {
        Long vid = insertVolunteer(Gender.MALE, LocalDate.now().minusYears(25), Grade.COLLEGE_1);
        Long aid = insertActivity(a -> a.setNeedAudit(0));
        Long slot = insertSlot(aid, A_START, A_START.plusHours(2));
        enrollmentService.enroll(aid, List.of(slot), vid);

        int cancelled = enrollmentService.cancel(aid, vid);
        assertEquals(1, cancelled);

        int n = enrollmentService.enroll(aid, List.of(slot), vid);
        assertEquals(1, n, "取消后应可再次报名");
    }

    // ---------- 报名和取消都按场次（XH55）----------

    @Test
    void enroll_otherSlotOfSameActivity_allowed() {
        Long vid = insertVolunteer(Gender.MALE, LocalDate.now().minusYears(25), Grade.COLLEGE_1);
        Long aid = insertActivity(a -> a.setNeedAudit(0));
        Long s1 = insertSlot(aid, A_START, A_START.plusHours(2));
        Long s2 = insertSlot(aid, A_START.plusHours(3), A_START.plusHours(5));
        enrollmentService.enroll(aid, List.of(s1), vid);

        assertEquals(1, enrollmentService.enroll(aid, List.of(s2), vid), "同一活动的另一场可以补报");
        assertEquals(Set.of(s1, s2), activeSlots(aid, vid));
    }

    /** 表上没有唯一键，「一人一场至多一条」全靠人维度的锁。 */
    @Test
    void enroll_sameSlotAtOnce_onlyOneRow() throws Exception {
        Long vid = insertVolunteer(Gender.MALE, LocalDate.now().minusYears(25), Grade.COLLEGE_1);
        Long aid = insertActivity(a -> a.setNeedAudit(0));
        Long slot = insertSlot(aid, A_START, A_START.plusHours(2));
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Integer>> results = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            results.add(pool.submit(() -> {
                start.await();
                return enrollmentService.enroll(aid, List.of(slot), vid);
            }));
        }
        start.countDown();
        int succeeded = 0;
        int rejected = 0;
        for (Future<Integer> f : results) {
            try {
                succeeded += f.get(60, TimeUnit.SECONDS);
            } catch (ExecutionException e) {
                assertInstanceOf(BusinessException.class, e.getCause());
                rejected++;
            }
        }
        pool.shutdown();
        assertEquals(1, succeeded);
        assertEquals(threads - 1, rejected);
        assertEquals(1, enrollmentCount(aid, vid), "库里只有一条");
    }

    /** 名额：发布时填的需求人数就是上限，取消后放出来的名额别人能报。 */
    @Test
    void enroll_slotFull_rejected_andCancelFreesTheSeat() {
        Long aid = insertActivity(a -> a.setNeedAudit(0));
        Long slot = insertSlot(aid, A_START, A_START.plusHours(2));
        setNeedCount(slot, 2);
        Long first = newVolunteer();
        Long second = newVolunteer();
        Long third = newVolunteer();
        enrollmentService.enroll(aid, List.of(slot), first);
        enrollmentService.enroll(aid, List.of(slot), second);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> enrollmentService.enroll(aid, List.of(slot), third));
        assertTrue(ex.getMessage().startsWith("已满员："), ex.getMessage());

        enrollmentService.cancel(aid, first);
        assertEquals(1, enrollmentService.enroll(aid, List.of(slot), third));
        assertEquals(Long.valueOf(2), enrollmentMapper.takenBySlot(aid).get(slot));
    }

    @Test
    void enroll_pendingTakesTheSeat_rejectedFreesIt() {
        Long aid = insertActivity(a -> a.setNeedAudit(1));
        Long slot = insertSlot(aid, A_START, A_START.plusHours(2));
        setNeedCount(slot, 1);
        Long pending = newVolunteer();
        enrollmentService.enroll(aid, List.of(slot), pending);

        Long next = newVolunteer();
        assertThrows(BusinessException.class, () -> enrollmentService.enroll(aid, List.of(slot), next));

        ActivityEnrollment row = latestEnrollment(aid, pending);
        row.setStatus(2);
        enrollmentMapper.updateById(row);
        assertEquals(1, enrollmentService.enroll(aid, List.of(slot), next));
    }

    @Test
    void enroll_unlimitedSlot_isNeverFull() {
        Long aid = insertActivity(a -> a.setNeedAudit(0));
        Long slot = insertSlot(aid, A_START, A_START.plusHours(2));
        setNeedCount(slot, 0);
        for (int i = 0; i < 3; i++) {
            assertEquals(1, enrollmentService.enroll(aid, List.of(slot), newVolunteer()));
        }
    }

    @Test
    void enroll_oneOfTheSlotsFull_rejectedWhole() {
        Long aid = insertActivity(a -> {
            a.setNeedAudit(0);
            a.setMaxProjects(2);
        });
        Long free = insertSlot(aid, A_START, A_START.plusHours(2));
        Long full = insertSlot(aid, A_START.plusHours(3), A_START.plusHours(5));
        setNeedCount(full, 1);
        enrollmentService.enroll(aid, List.of(full), newVolunteer());

        Long vid = newVolunteer();
        assertThrows(BusinessException.class, () -> enrollmentService.enroll(aid, List.of(free, full), vid));
        assertEquals(Set.of(), activeSlots(aid, vid), "有一场满了就整批不报");
    }

    /** 需求和 V10：现场负责人不占活动人数。 */
    @Test
    void enroll_siteLeaderDoesNotTakeASeat() {
        Long aid = insertActivity(a -> a.setNeedAudit(0));
        Long slot = insertSlot(aid, A_START, A_START.plusHours(2));
        setNeedCount(slot, 1);
        Long leader = newVolunteer();
        enrollmentService.enroll(aid, List.of(slot), leader);
        ActivityLeader row = new ActivityLeader();
        row.setActivityId(aid);
        row.setLeaderType(1);
        row.setVolunteerId(leader);
        leaderMapper.insert(row);

        assertEquals(1, enrollmentService.enroll(aid, List.of(slot), newVolunteer()));
        assertEquals(Long.valueOf(1), enrollmentMapper.takenBySlot(aid).get(slot), "负责人不算，只算另一个人");
    }

    /** 负责人本来就不占名额，这一场满了他也能报。 */
    @Test
    void enroll_siteLeaderCanEnrollIntoAFullSlot() {
        Long aid = insertActivity(a -> a.setNeedAudit(0));
        Long slot = insertSlot(aid, A_START, A_START.plusHours(2));
        setNeedCount(slot, 1);
        enrollmentService.enroll(aid, List.of(slot), newVolunteer());
        Long leader = newVolunteer();
        ActivityLeader row = new ActivityLeader();
        row.setActivityId(aid);
        row.setLeaderType(1);
        row.setVolunteerId(leader);
        leaderMapper.insert(row);

        assertEquals(1, enrollmentService.enroll(aid, List.of(slot), leader));
    }

    @Test
    void proxyEnroll_siteLeaderInTheBatchTakesNoSeat() {
        Long actor = newVolunteer();
        Long leader = newVolunteer();
        Long other = newVolunteer();
        insertGroupWithMembers(actor, List.of(leader, other));
        Long aid = insertActivity(a -> a.setNeedAudit(0));
        Long slot = insertSlot(aid, A_START, A_START.plusHours(2));
        setNeedCount(slot, 1);
        ActivityLeader row = new ActivityLeader();
        row.setActivityId(aid);
        row.setLeaderType(1);
        row.setVolunteerId(leader);
        leaderMapper.insert(row);
        ProxyEnrollDTO dto = new ProxyEnrollDTO();
        dto.setVolunteerIds(List.of(leader, other));
        dto.setSlotIds(List.of(slot));

        assertEquals(2, enrollmentService.proxyEnroll(aid, dto, actor), "两个人只占一个名额");
    }

    /** 不限人数的活动不排活动锁：别人占着这把锁时照样能报。 */
    @Test
    void enroll_unlimitedSlot_doesNotQueueOnTheActivityLock() throws Exception {
        Long aid = insertActivity(a -> a.setNeedAudit(0));
        Long unlimited = insertSlot(aid, A_START, A_START.plusHours(2));
        setNeedCount(unlimited, 0);
        Long vid = newVolunteer();
        RLock lock = redissonClient.getLock("lock:enroll:activity:" + aid);
        ExecutorService holder = Executors.newSingleThreadExecutor();
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        holder.submit(() -> {
            lock.lock();
            held.countDown();
            release.await();
            lock.unlock();
            return null;
        });
        assertTrue(held.await(10, TimeUnit.SECONDS));
        try {
            assertEquals(1, enrollmentService.enroll(aid, List.of(unlimited), vid), "不等锁");
        } finally {
            release.countDown();
            holder.shutdown();
        }
    }

    @Test
    void proxyEnroll_notEnoughSeatsForTheBatch_rejectedWhole() {
        Long actor = newVolunteer();
        Long t1 = newVolunteer();
        Long t2 = newVolunteer();
        insertGroupWithMembers(actor, List.of(t1, t2));
        Long aid = insertActivity(a -> a.setNeedAudit(0));
        Long slot = insertSlot(aid, A_START, A_START.plusHours(2));
        setNeedCount(slot, 2);
        enrollmentService.enroll(aid, List.of(slot), newVolunteer());
        ProxyEnrollDTO dto = new ProxyEnrollDTO();
        dto.setVolunteerIds(List.of(t1, t2));
        dto.setSlotIds(List.of(slot));

        BusinessException ex = assertThrows(BusinessException.class, () -> enrollmentService.proxyEnroll(aid, dto, actor));
        assertTrue(ex.getMessage().startsWith("只剩 1 个名额："), ex.getMessage());
        assertEquals(Set.of(), activeSlots(aid, t1), "放不下这一批就都不报");
        assertEquals(Set.of(), activeSlots(aid, t2));

        dto.setVolunteerIds(List.of(t1));
        assertEquals(1, enrollmentService.proxyEnroll(aid, dto, actor));
    }

    /** 代报名里有人本身不能报时，告诉报名的人是谁不能报，而不是笼统说名额不够。 */
    @Test
    void proxyEnroll_alreadyEnrolledTarget_reportedBeforeQuota() {
        Long actor = newVolunteer();
        Long target = newVolunteer();
        insertGroupWithMembers(actor, List.of(target));
        Long aid = insertActivity(a -> a.setNeedAudit(0));
        Long slot = insertSlot(aid, A_START, A_START.plusHours(2));
        setNeedCount(slot, 1);
        enrollmentService.enroll(aid, List.of(slot), target);
        ProxyEnrollDTO dto = new ProxyEnrollDTO();
        dto.setVolunteerIds(List.of(target));
        dto.setSlotIds(List.of(slot));

        BusinessException ex = assertThrows(BusinessException.class, () -> enrollmentService.proxyEnroll(aid, dto, actor));
        assertTrue(ex.getMessage().endsWith("已报名该场次"), ex.getMessage());
    }

    @Test
    void manualEnroll_canGoOverTheQuota() {
        Long aid = insertActivity(a -> a.setNeedAudit(0));
        Long slot = insertSlot(aid, A_START, A_START.plusHours(2));
        setNeedCount(slot, 1);
        enrollmentService.enroll(aid, List.of(slot), newVolunteer());

        assertEquals(1, enrollmentService.manualEnroll(aid, newVolunteer(), List.of(slot), 1L));
        assertEquals(Long.valueOf(2), enrollmentMapper.takenBySlot(aid).get(slot));
    }

    /** 不同的人抢最后几个名额：志愿者锁挡不住，靠活动维度的锁。去掉它这条会超员。 */
    @Test
    void enroll_differentVolunteersRaceForLastSeats_neverOverbooked() throws Exception {
        Long aid = insertActivity(a -> a.setNeedAudit(0));
        Long slot = insertSlot(aid, A_START, A_START.plusHours(2));
        int seats = 3;
        setNeedCount(slot, seats);
        int threads = 12;
        List<Long> volunteers = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            volunteers.add(newVolunteer());
        }
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Integer>> results = new ArrayList<>();
        for (Long vid : volunteers) {
            results.add(pool.submit(() -> {
                start.await();
                return enrollmentService.enroll(aid, List.of(slot), vid);
            }));
        }
        start.countDown();
        int succeeded = 0;
        int full = 0;
        for (Future<Integer> f : results) {
            try {
                succeeded += f.get(60, TimeUnit.SECONDS);
            } catch (ExecutionException e) {
                assertInstanceOf(BusinessException.class, e.getCause());
                assertTrue(e.getCause().getMessage().startsWith("已满员："), e.getCause().getMessage());
                full++;
            }
        }
        pool.shutdown();
        assertEquals(seats, succeeded);
        assertEquals(threads - seats, full);
        assertEquals(Long.valueOf(seats), enrollmentMapper.takenBySlot(aid).get(slot), "库里没有超员");
    }

    /** 报名、代报名、取消交替：取消放出来的名额可以被抢，最后不超员。 */
    @Test
    void enroll_proxyAndCancelInterleaved_neverOverbooked() throws Exception {
        Long aid = insertActivity(a -> a.setNeedAudit(0));
        Long slot = insertSlot(aid, A_START, A_START.plusHours(2));
        int seats = 3;
        setNeedCount(slot, seats);
        List<Long> enrolled = new ArrayList<>();
        for (int i = 0; i < seats; i++) {
            enrolled.add(newVolunteer());
            enrollmentService.enroll(aid, List.of(slot), enrolled.get(i));
        }
        Long actor = newVolunteer();
        Long t1 = newVolunteer();
        Long t2 = newVolunteer();
        insertGroupWithMembers(actor, List.of(t1, t2));
        ProxyEnrollDTO dto = new ProxyEnrollDTO();
        dto.setVolunteerIds(List.of(t1, t2));
        dto.setSlotIds(List.of(slot));

        List<Callable<Integer>> jobs = new ArrayList<>();
        enrolled.forEach(vid -> jobs.add(() -> enrollmentService.cancel(aid, vid)));
        jobs.add(() -> enrollmentService.proxyEnroll(aid, dto, actor));
        for (int i = 0; i < 8; i++) {
            Long vid = newVolunteer();
            jobs.add(() -> enrollmentService.enroll(aid, List.of(slot), vid));
        }
        ExecutorService pool = Executors.newFixedThreadPool(jobs.size());
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Integer>> results = new ArrayList<>();
        for (Callable<Integer> job : jobs) {
            results.add(pool.submit(() -> {
                start.await();
                return job.call();
            }));
        }
        start.countDown();
        int succeeded = 0;
        int rejected = 0;
        for (Future<Integer> f : results) {
            try {
                f.get(60, TimeUnit.SECONDS);
                succeeded++;
            } catch (ExecutionException e) {
                assertInstanceOf(BusinessException.class, e.getCause());
                rejected++;
            }
        }
        pool.shutdown();
        assertTrue(succeeded >= seats, "取消都要成功");
        assertTrue(rejected > 0, "人比名额多，总有人报不上");
        assertTrue(enrollmentMapper.takenBySlot(aid).getOrDefault(slot, 0L) <= seats, "不超员");
    }

    @Test
    void enroll_mixedWithAnEnrolledSlot_rejectedWhole() {
        Long vid = insertVolunteer(Gender.MALE, LocalDate.now().minusYears(25), Grade.COLLEGE_1);
        Long aid = insertActivity(a -> a.setNeedAudit(0));
        Long s1 = insertSlot(aid, A_START, A_START.plusHours(2));
        Long s2 = insertSlot(aid, A_START.plusHours(3), A_START.plusHours(5));
        enrollmentService.enroll(aid, List.of(s1), vid);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> enrollmentService.enroll(aid, List.of(s1, s2), vid));
        assertEquals("您已报名该场次", ex.getMessage());
        assertEquals(Set.of(s1), activeSlots(aid, vid), "一批里有重复就整批不报");
    }

    @Test
    void enroll_otherSlotOverlappingMine_rejected() {
        Long vid = insertVolunteer(Gender.MALE, LocalDate.now().minusYears(25), Grade.COLLEGE_1);
        Long aid = insertActivity(a -> a.setNeedAudit(0));
        Long s1 = insertSlot(aid, A_START, A_START.plusHours(2));
        Long s2 = insertSlot(aid, A_START.plusHours(1), A_START.plusHours(3));
        enrollmentService.enroll(aid, List.of(s1), vid);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> enrollmentService.enroll(aid, List.of(s2), vid));
        assertTrue(ex.getMessage().contains("时间"), ex.getMessage());
    }

    @Test
    void enroll_maxProjects_countsSlotsAlreadyEnrolled() {
        Long vid = insertVolunteer(Gender.MALE, LocalDate.now().minusYears(25), Grade.COLLEGE_1);
        Long aid = insertActivity(a -> {
            a.setNeedAudit(0);
            a.setMaxProjects(1);
        });
        Long s1 = insertSlot(aid, A_START, A_START.plusHours(2));
        Long s2 = insertSlot(aid, A_START.plusHours(3), A_START.plusHours(5));
        enrollmentService.enroll(aid, List.of(s1), vid);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> enrollmentService.enroll(aid, List.of(s2), vid));
        assertTrue(ex.getMessage().contains("最多可报名"), "分两次报也不能越过上限");
    }

    @Test
    void enroll_minProjects_countsSlotsAlreadyEnrolled() {
        Long vid = insertVolunteer(Gender.MALE, LocalDate.now().minusYears(25), Grade.COLLEGE_1);
        Long aid = insertActivity(a -> {
            a.setNeedAudit(0);
            a.setMinProjects(2);
        });
        Long s1 = insertSlot(aid, A_START, A_START.plusHours(2));
        Long s2 = insertSlot(aid, A_START.plusHours(3), A_START.plusHours(5));
        Long s3 = insertSlot(aid, A_START.plusHours(6), A_START.plusHours(7));
        enrollmentService.enroll(aid, List.of(s1, s2), vid);

        assertEquals(1, enrollmentService.enroll(aid, List.of(s3), vid), "已经报够下限，再补一场不用凑够两场");
    }

    @Test
    void cancel_selectedSlotOnly_othersStay_andCanEnrollBack() {
        Long vid = insertVolunteer(Gender.MALE, LocalDate.now().minusYears(25), Grade.COLLEGE_1);
        Long aid = insertActivity(a -> a.setNeedAudit(0));
        Long s1 = insertSlot(aid, A_START, A_START.plusHours(2));
        Long s2 = insertSlot(aid, A_START.plusHours(3), A_START.plusHours(5));
        Long s3 = insertSlot(aid, A_START.plusHours(6), A_START.plusHours(7));
        enrollmentService.enroll(aid, List.of(s1, s2, s3), vid);

        assertEquals(2, enrollmentService.cancel(aid, List.of(s2, s3, s2), vid), "重复传的场次只算一次");
        assertEquals(Set.of(s1), activeSlots(aid, vid), "没选的场次不动");

        assertEquals(1, enrollmentService.enroll(aid, List.of(s2), vid), "取消的那一场可以报回来");
        assertEquals(Set.of(s1, s2), activeSlots(aid, vid));
    }

    @Test
    void cancel_slotIdsEmptyOrNull_meansAllMySlots() {
        Long vid = insertVolunteer(Gender.MALE, LocalDate.now().minusYears(25), Grade.COLLEGE_1);
        Long aid = insertActivity(a -> a.setNeedAudit(0));
        Long s1 = insertSlot(aid, A_START, A_START.plusHours(2));
        Long s2 = insertSlot(aid, A_START.plusHours(3), A_START.plusHours(5));
        enrollmentService.enroll(aid, List.of(s1, s2), vid);

        assertEquals(2, enrollmentService.cancel(aid, null, vid));
        assertEquals(Set.of(), activeSlots(aid, vid));
    }

    @Test
    void cancel_slotNotEnrolled_rejectedWhole() {
        Long vid = insertVolunteer(Gender.MALE, LocalDate.now().minusYears(25), Grade.COLLEGE_1);
        Long aid = insertActivity(a -> a.setNeedAudit(0));
        Long s1 = insertSlot(aid, A_START, A_START.plusHours(2));
        Long s2 = insertSlot(aid, A_START.plusHours(3), A_START.plusHours(5));
        enrollmentService.enroll(aid, List.of(s1), vid);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> enrollmentService.cancel(aid, List.of(s1, s2), vid));
        assertEquals("您未报名所选场次", ex.getMessage());
        assertEquals(Set.of(s1), activeSlots(aid, vid), "一批里有没报过的场次就整批不取消");
    }

    /** 第一场签到了、第二场不去了：只能取消第二场，整活动取消也不能把第一场的报名作废。 */
    @Test
    void cancel_checkedInSlot_rejected_otherSlotStillCancellable() {
        Long vid = insertVolunteer(Gender.MALE, LocalDate.now().minusYears(25), Grade.COLLEGE_1);
        Long aid = insertActivity(a -> a.setNeedAudit(0));
        Long s1 = insertSlot(aid, A_START, A_START.plusHours(2));
        Long s2 = insertSlot(aid, A_START.plusHours(3), A_START.plusHours(5));
        enrollmentService.enroll(aid, List.of(s1, s2), vid);
        insertCheckIn(aid, s1, vid);

        assertEquals("已签到的场次不能取消", assertThrows(BusinessException.class,
                () -> enrollmentService.cancel(aid, List.of(s1), vid)).getMessage());
        assertEquals("已签到的场次不能取消", assertThrows(BusinessException.class,
                () -> enrollmentService.cancel(aid, vid)).getMessage());
        assertEquals(Set.of(s1, s2), activeSlots(aid, vid));

        assertEquals(1, enrollmentService.cancel(aid, List.of(s2), vid));
        assertEquals(Set.of(s1), activeSlots(aid, vid));
    }

    /** 负责人标了缺席的考勤行没有签到时间，不算签到过。 */
    @Test
    void cancel_attendanceRowWithoutCheckIn_stillCancellable() {
        Long vid = insertVolunteer(Gender.MALE, LocalDate.now().minusYears(25), Grade.COLLEGE_1);
        Long aid = insertActivity(a -> a.setNeedAudit(0));
        Long s1 = insertSlot(aid, A_START, A_START.plusHours(2));
        enrollmentService.enroll(aid, List.of(s1), vid);
        insertAttendance(aid, s1, vid, null);

        assertEquals(1, enrollmentService.cancel(aid, List.of(s1), vid));
    }

    @Test
    void cancel_belowMinProjects_rejected_butAllTogetherAllowed() {
        Long vid = insertVolunteer(Gender.MALE, LocalDate.now().minusYears(25), Grade.COLLEGE_1);
        Long aid = insertActivity(a -> {
            a.setNeedAudit(0);
            a.setMinProjects(2);
        });
        Long s1 = insertSlot(aid, A_START, A_START.plusHours(2));
        Long s2 = insertSlot(aid, A_START.plusHours(3), A_START.plusHours(5));
        Long s3 = insertSlot(aid, A_START.plusHours(6), A_START.plusHours(7));
        enrollmentService.enroll(aid, List.of(s1, s2, s3), vid);

        assertEquals(1, enrollmentService.cancel(aid, List.of(s3), vid), "剩两场还够下限");
        BusinessException ex = assertThrows(BusinessException.class,
                () -> enrollmentService.cancel(aid, List.of(s2), vid));
        assertTrue(ex.getMessage().contains("至少需报名 2 个项目"), ex.getMessage());
        assertEquals(Set.of(s1, s2), activeSlots(aid, vid));

        assertEquals(2, enrollmentService.cancel(aid, List.of(s1, s2), vid), "一起取消没有下限的问题");
    }

    @Test
    void proxyEnroll_addsOtherSlot_butNotOneAlreadyEnrolled() {
        Long actor = insertVolunteer(Gender.MALE, LocalDate.now().minusYears(22), Grade.COLLEGE_1);
        Long target = insertVolunteer(Gender.MALE, LocalDate.now().minusYears(22), Grade.COLLEGE_1);
        insertGroupWithMembers(actor, List.of(target));
        Long aid = insertActivity(a -> {
            a.setNeedAudit(0);
            a.setMaxProjects(2);
        });
        Long s1 = insertSlot(aid, A_START, A_START.plusHours(2));
        Long s2 = insertSlot(aid, A_START.plusHours(3), A_START.plusHours(5));
        Long s3 = insertSlot(aid, A_START.plusHours(6), A_START.plusHours(7));
        enrollmentService.enroll(aid, List.of(s1), target);
        ProxyEnrollDTO dto = new ProxyEnrollDTO();
        dto.setVolunteerIds(List.of(target));

        dto.setSlotIds(List.of(s1));
        assertTrue(assertThrows(BusinessException.class, () -> enrollmentService.proxyEnroll(aid, dto, actor))
                .getMessage().contains("已报名该场次"));

        dto.setSlotIds(List.of(s2));
        assertEquals(1, enrollmentService.proxyEnroll(aid, dto, actor));
        assertEquals(Set.of(s1, s2), activeSlots(aid, target));

        dto.setSlotIds(List.of(s3));
        assertTrue(assertThrows(BusinessException.class, () -> enrollmentService.proxyEnroll(aid, dto, actor))
                .getMessage().contains("最多可报名"), "上限按被代的人自己已报的场次算");
    }

    @Test
    void enroll_belowMinProjects_rejected() {
        Long vid = insertVolunteer(Gender.MALE, LocalDate.now().minusYears(25), Grade.COLLEGE_1);
        Long aid = insertActivity(a -> {
            a.setNeedAudit(0);
            a.setMinProjects(2);
        });
        Long slot = insertSlot(aid, A_START, A_START.plusHours(2));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> enrollmentService.enroll(aid, List.of(slot), vid));
        assertTrue(ex.getMessage().contains("至少需报名"));
    }

    @Test
    void enroll_aboveMaxProjects_rejected() {
        Long vid = insertVolunteer(Gender.MALE, LocalDate.now().minusYears(25), Grade.COLLEGE_1);
        Long aid = insertActivity(a -> {
            a.setNeedAudit(0);
            a.setMaxProjects(1);
        });
        Long s1 = insertSlot(aid, A_START, A_START.plusHours(2));
        Long s2 = insertSlot(aid, A_START.plusHours(3), A_START.plusHours(5));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> enrollmentService.enroll(aid, List.of(s1, s2), vid));
        assertTrue(ex.getMessage().contains("最多可报名"));
    }

    @Test
    void eligibility_genderMismatch_rejected() {
        Long vid = insertVolunteer(Gender.FEMALE, LocalDate.now().minusYears(25), Grade.COLLEGE_1);
        Long aid = insertActivity(a -> {
            a.setNeedAudit(0);
            a.setRequireGender(1); // 仅限男
        });
        Long slot = insertSlot(aid, A_START, A_START.plusHours(2));

        assertThrows(BusinessException.class, () -> enrollmentService.enroll(aid, List.of(slot), vid));
    }

    @Test
    void eligibility_ageBelowMin_rejected() {
        Long vid = insertVolunteer(Gender.MALE, LocalDate.now().minusYears(15), Grade.GRADE_9);
        Long aid = insertActivity(a -> {
            a.setNeedAudit(0);
            a.setRequireMinAge(18);
        });
        Long slot = insertSlot(aid, A_START, A_START.plusHours(2));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> enrollmentService.enroll(aid, List.of(slot), vid));
        assertTrue(ex.getMessage().contains("年龄"));
    }

    @Test
    void eligibility_minJoinCount_rejected() {
        Long vid = insertVolunteer(Gender.MALE, LocalDate.now().minusYears(25), Grade.COLLEGE_1);
        Long aid = insertActivity(a -> {
            a.setNeedAudit(0);
            a.setRequireMinJoinCount(3);
        });
        Long slot = insertSlot(aid, A_START, A_START.plusHours(2));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> enrollmentService.enroll(aid, List.of(slot), vid));
        assertTrue(ex.getMessage().contains("已参加活动次数不足"));
    }

    @Test
    void minJoinCount_countsDistinctActivities_notRows() {
        // 历史：在「同一个」活动里有 2 条已通过报名（2 个时间段）→ 应算 1 场，不是 2 场
        Long vid = insertVolunteer(Gender.MALE, LocalDate.now().minusYears(25), Grade.COLLEGE_1);
        Long hist = insertActivity(a -> a.setNeedAudit(0));
        Long h1 = insertSlot(hist, A_START.plusHours(4), A_START.plusHours(5));
        Long h2 = insertSlot(hist, A_START.plusHours(6), A_START.plusHours(7));
        insertApprovedEnrollment(hist, h1, vid);
        insertApprovedEnrollment(hist, h2, vid);
        confirmParticipation(hist, h1, vid, 60);
        confirmParticipation(hist, h2, vid, 60);
        Long aid = insertActivity(a -> {
            a.setNeedAudit(0);
            a.setRequireMinJoinCount(2);
        });
        Long slot = insertSlot(aid, A_START, A_START.plusHours(2));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> enrollmentService.enroll(aid, List.of(slot), vid),
                "同一活动的多个时间段只算 1 场，不应满足 ≥2 场门槛");
        assertTrue(ex.getMessage().contains("已参加活动次数不足"));
    }

    @Test
    void minJoinCount_twoDistinctActivities_passes() {
        // 历史：2 个「不同」活动各 1 条已通过报名 → 算 2 场，满足 ≥2 门槛
        Long vid = insertVolunteer(Gender.MALE, LocalDate.now().minusYears(25), Grade.COLLEGE_1);
        Long hist1 = insertActivity(a -> a.setNeedAudit(0));
        insertApprovedEnrollment(hist1, insertSlot(hist1, A_START.plusHours(4), A_START.plusHours(5)), vid);
        Long hist2 = insertActivity(a -> a.setNeedAudit(0));
        insertApprovedEnrollment(hist2, insertSlot(hist2, A_START.plusHours(6), A_START.plusHours(7)), vid);

        Long aid = insertActivity(a -> {
            a.setNeedAudit(0);
            a.setRequireMinJoinCount(2);
        });
        Long slot = insertSlot(aid, A_START, A_START.plusHours(2));

        assertThrows(BusinessException.class, () -> enrollmentService.enroll(aid, List.of(slot), vid),
                "只有报名通过不能算参加");
        insertConfirmedAttendance(vid, 60);
        insertConfirmedAttendance(vid, 60);
        assertEquals(1, enrollmentService.enroll(aid, List.of(slot), vid), "确认两个活动后满足门槛");
    }

    @Test
    void eligibility_minJoinMinutes_rejected() {
        Long vid = insertVolunteer(Gender.MALE, LocalDate.now().minusYears(25), Grade.COLLEGE_1);
        Long aid = insertActivity(a -> {
            a.setNeedAudit(0);
            a.setRequireMinJoinMinutes(120);   // 需累计 ≥120 分钟已确认服务时长
        });
        Long slot = insertSlot(aid, A_START, A_START.plusHours(2));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> enrollmentService.enroll(aid, List.of(slot), vid));
        assertTrue(ex.getMessage().contains("已参加服务时长不足"));
    }

    @Test
    void eligibility_minJoinMinutes_passesWhenEnough() {
        Long vid = insertVolunteer(Gender.MALE, LocalDate.now().minusYears(25), Grade.COLLEGE_1);
        insertConfirmedAttendance(vid, 120);   // 历史已确认 120 分钟
        Long aid = insertActivity(a -> {
            a.setNeedAudit(0);
            a.setRequireMinJoinMinutes(120);
        });
        Long slot = insertSlot(aid, A_START, A_START.plusHours(2));

        assertEquals(1, enrollmentService.enroll(aid, List.of(slot), vid), "已确认时长达标应通过");
    }

    @Test
    void enroll_beforeOpenVolunteer_rejected() {
        Long vid = insertVolunteer(Gender.MALE, LocalDate.now().minusYears(25), Grade.COLLEGE_1);
        Long aid = insertActivity(a -> {
            a.setNeedAudit(0);
            a.setEnrollOpenVolunteer(LocalDateTime.now().plusHours(1));   // 1h 后才开放
        });
        Long slot = insertSlot(aid, A_START, A_START.plusHours(2));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> enrollmentService.enroll(aid, List.of(slot), vid));
        assertEquals("尚未开放报名", ex.getMessage());
    }

    @Test
    void enroll_pastEnrollDeadline_rejected() {
        Long vid = insertVolunteer(Gender.MALE, LocalDate.now().minusYears(25), Grade.COLLEGE_1);
        Long aid = insertActivity(a -> {
            a.setNeedAudit(0);
            a.setEnrollDeadline(LocalDateTime.now().minusHours(1));
        });
        Long slot = insertSlot(aid, A_START, A_START.plusHours(2));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> enrollmentService.enroll(aid, List.of(slot), vid));
        assertEquals("报名已截止", ex.getMessage());
    }

    @Test
    void cancel_pastCancelDeadline_rejected() {
        Long vid = insertVolunteer(Gender.MALE, LocalDate.now().minusYears(25), Grade.COLLEGE_1);
        // 先报名（取消截止在未来），再把活动的取消截止改到过去，模拟过期
        Long aid = insertActivity(a -> a.setNeedAudit(0));
        Long slot = insertSlot(aid, A_START, A_START.plusHours(2));
        enrollmentService.enroll(aid, List.of(slot), vid);

        Activity a = activityMapper.selectById(aid);
        a.setCancelDeadline(LocalDateTime.now().minusHours(1));
        activityMapper.updateById(a);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> enrollmentService.cancel(aid, vid));
        assertEquals("已过取消报名截止时间", ex.getMessage());
    }

    @Test
    void cancel_finishedActivity_rejected() {
        Long vid = insertVolunteer(Gender.MALE, LocalDate.now().minusYears(25), Grade.COLLEGE_1);
        Long aid = insertActivity(a -> a.setNeedAudit(0));
        Long slot = insertSlot(aid, A_START, A_START.plusHours(2));
        enrollmentService.enroll(aid, List.of(slot), vid);

        // 活动结束后（cancelDeadline 为空）也不应允许取消
        Activity a = activityMapper.selectById(aid);
        a.setStatus(2);
        activityMapper.updateById(a);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> enrollmentService.cancel(aid, vid));
        assertEquals("活动已结束或已取消，无法取消报名", ex.getMessage());
    }

    @Test
    void cancel_notEnrolled_rejected() {
        Long vid = insertVolunteer(Gender.MALE, LocalDate.now().minusYears(25), Grade.COLLEGE_1);
        Long aid = insertActivity(a -> a.setNeedAudit(0));
        insertSlot(aid, A_START, A_START.plusHours(2));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> enrollmentService.cancel(aid, vid));
        assertEquals("您未报名该活动", ex.getMessage());
    }

    @Test
    void timeConflict_acrossActivities_rejected() {
        Long vid = insertVolunteer(Gender.MALE, LocalDate.now().minusYears(25), Grade.COLLEGE_1);
        // 活动1：报名占用 A_START ~ +2h
        Long a1 = insertActivity(a -> a.setNeedAudit(0));
        Long s1 = insertSlot(a1, A_START, A_START.plusHours(2));
        enrollmentService.enroll(a1, List.of(s1), vid);

        // 活动2：时间段与活动1重叠（+1h ~ +3h）
        Long a2 = insertActivity(a -> a.setNeedAudit(0));
        Long s2 = insertSlot(a2, A_START.plusHours(1), A_START.plusHours(3));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> enrollmentService.enroll(a2, List.of(s2), vid));
        assertTrue(ex.getMessage().contains("时间冲突"));
    }

    /**
     * 取消的活动不再占着报过名的人的时间：取消刻意保留报名数据（状态仍是「已通过」），
     * 不剔除的话协会取消一场、同一时间另发一场时，原先报过名的人全都报不上。
     */
    @Test
    void timeConflict_ignoresCancelledActivity() {
        Long vid = insertVolunteer(Gender.MALE, LocalDate.now().minusYears(25), Grade.COLLEGE_1);
        Long a1 = insertActivity(a -> a.setNeedAudit(0));
        Long s1 = insertSlot(a1, A_START, A_START.plusHours(2));
        enrollmentService.enroll(a1, List.of(s1), vid);
        Activity cancelled = new Activity();
        cancelled.setId(a1);
        cancelled.setStatus(ActivityStatus.CANCELLED);
        activityMapper.updateById(cancelled);

        Long a2 = insertActivity(a -> a.setNeedAudit(0));
        Long s2 = insertSlot(a2, A_START, A_START.plusHours(2));
        enrollmentService.enroll(a2, List.of(s2), vid);
        assertEquals(1, enrollmentMapper.selectCount(Wrappers.<ActivityEnrollment>lambdaQuery()
                .eq(ActivityEnrollment::getActivityId, a2).eq(ActivityEnrollment::getVolunteerId, vid)));
    }

    @Test
    void enroll_nullDeadline_pastEndTime_rejected() {
        // 报名截止留空（脏数据 null）但活动已结束（endTime 过去）→ 按 endTime 兜底，拒绝报名
        Long vid = insertVolunteer(Gender.MALE, LocalDate.now().minusYears(25), Grade.COLLEGE_1);
        Long aid = insertActivity(a -> {
            a.setNeedAudit(0);
            a.setStartTime(LocalDateTime.now().minusHours(3));
            a.setEndTime(LocalDateTime.now().minusHours(1));   // 已结束，enrollDeadline 不设=null
        });
        Long slot = insertSlot(aid, LocalDateTime.now().minusHours(3), LocalDateTime.now().minusHours(1));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> enrollmentService.enroll(aid, List.of(slot), vid));
        assertEquals("报名已截止", ex.getMessage());
    }

    @Test
    void enroll_duringActivity_allowed() {
        // 进行中活动（开始过去、结束未来），报名截止留空=结束时间兜底 → 仍可报名（修复「进行中报名已截止」）
        Long vid = insertVolunteer(Gender.MALE, LocalDate.now().minusYears(25), Grade.COLLEGE_1);
        Long aid = insertActivity(a -> {
            a.setNeedAudit(0);
            a.setStartTime(LocalDateTime.now().minusHours(1));
            a.setEndTime(LocalDateTime.now().plusHours(2));
        });
        Long slot = insertSlot(aid, LocalDateTime.now().minusHours(1), LocalDateTime.now().plusHours(2));

        assertEquals(1, enrollmentService.enroll(aid, List.of(slot), vid),
                "进行中活动(截止默认=结束)仍可报名");
    }

    @Test
    void cancel_nullDeadline_pastEndTime_rejected() {
        // 取消截止留空（null）；活动结束（endTime 过去）但 status 仍=1（结束只改 run_status）→ 按 endTime 兜底拒绝
        Long vid = insertVolunteer(Gender.MALE, LocalDate.now().minusYears(25), Grade.COLLEGE_1);
        Long aid = insertActivity(a -> a.setNeedAudit(0));   // endTime 未来，先能报名；cancelDeadline=null
        Long slot = insertSlot(aid, A_START, A_START.plusHours(2));
        enrollmentService.enroll(aid, List.of(slot), vid);

        // 把结束时间移到过去（status 保持 1），模拟「活动已结束但发布态未变」
        Activity a = activityMapper.selectById(aid);
        a.setEndTime(LocalDateTime.now().minusHours(1));
        activityMapper.updateById(a);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> enrollmentService.cancel(aid, vid));
        assertEquals("已过取消报名截止时间", ex.getMessage());
    }

    // ---------- 代报名 ----------

    @Test
    void proxyEnroll_sameGroup_writesProxyBy() {
        Long actor = insertVolunteer(Gender.MALE, LocalDate.now().minusYears(22), Grade.COLLEGE_1);
        Long t1 = insertVolunteer(Gender.MALE, LocalDate.now().minusYears(22), Grade.COLLEGE_1);
        Long t2 = insertVolunteer(Gender.FEMALE, LocalDate.now().minusYears(22), Grade.COLLEGE_1);
        Long groupId = insertGroupWithMembers(actor, List.of(t1, t2));

        Long aid = insertActivity(a -> a.setNeedAudit(0));
        Long slot = insertSlot(aid, A_START, A_START.plusHours(2));

        ProxyEnrollDTO dto = new ProxyEnrollDTO();
        dto.setVolunteerIds(List.of(t1, t2));
        dto.setSlotIds(List.of(slot));

        int n = enrollmentService.proxyEnroll(aid, dto, actor);
        assertEquals(2, n, "两个 target × 1 slot");

        // 落库 proxy_by_volunteer_id = actor
        ActivityEnrollment e1 = latestEnrollment(aid, t1);
        ActivityEnrollment e2 = latestEnrollment(aid, t2);
        assertEquals(actor, e1.getProxyByVolunteerId());
        assertEquals(actor, e2.getProxyByVolunteerId());
        assertEquals(Integer.valueOf(1), e1.getStatus(), "needAudit=0 → 直接通过");
        // 群 id 仅用于断言 setup 成功，避免编译告警未使用
        assertTrue(groupId > 0);
    }

    /**
     * 处置闸门必须挡住<b>代报名</b>这条入口，而不只是自助报名。
     *
     * <p>删掉 {@code doProxyEnroll} 里那道闸门，本用例必须变红——上一轮那条
     * 「代报名与补录」的用例其实只调了 {@code manualEnroll}，代报名这条路当时是没人守的。
     * 代报名同样能把人放进活动：同组的人替他报一次，处罚就绕过去了。</p>
     *
     * <p>整批回滚也一并压住：一个 target 被挡，整个事务不能只落下另一个。</p>
     */
    @Test
    void proxyEnroll_targetUnderSanction_rejectedRollsBackAll() {
        Long actor = insertVolunteer(Gender.MALE, LocalDate.now().minusYears(22), Grade.COLLEGE_1);
        Long clean = insertVolunteer(Gender.MALE, LocalDate.now().minusYears(22), Grade.COLLEGE_1);
        Long punished = insertVolunteer(Gender.FEMALE, LocalDate.now().minusYears(22), Grade.COLLEGE_1);
        insertGroupWithMembers(actor, List.of(clean, punished));
        sanctionService.impose(punished, VolunteerSanction.SOURCE_REWARD_PUNISH, 90_001L,
                SanctionScope.ACTIVITY, 7);

        Long aid = insertActivity(a -> a.setNeedAudit(0));
        Long slot = insertSlot(aid, A_START, A_START.plusHours(2));
        ProxyEnrollDTO dto = new ProxyEnrollDTO();
        dto.setVolunteerIds(List.of(clean, punished));
        dto.setSlotIds(List.of(slot));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> enrollmentService.proxyEnroll(aid, dto, actor),
                "代报名绕过处罚 = 处罚等于没执行");
        assertTrue(ex.getMessage().contains("限制参加活动"), "实际：" + ex.getMessage());
        assertEquals(0L, enrollmentMapper.selectCount(Wrappers.<ActivityEnrollment>lambdaQuery()
                        .eq(ActivityEnrollment::getActivityId, aid)),
                "一个 target 被挡 → 整批回滚，没受罚的那个也不该报上");
    }

    /**
     * 处置闸门在代报名里<b>必须排在同组校验之后</b>：否则任何人传一串陌生 id，
     * 就能从报错文案里读出「这些人有没有被处罚、罚到几号」——那是别人的处分信息。
     *
     * <p>把 {@code doProxyEnroll} 里两句的顺序调换，本用例会变红：报错会从「不在同一小组」
     * 变成带解除时间的处罚提示。</p>
     */
    @Test
    void proxyEnroll_strangerUnderSanction_reportsGroupNotPunishment() {
        Long actor = insertVolunteer(Gender.MALE, LocalDate.now().minusYears(22), Grade.COLLEGE_1);
        Long member = insertVolunteer(Gender.MALE, LocalDate.now().minusYears(22), Grade.COLLEGE_1);
        Long stranger = insertVolunteer(Gender.FEMALE, LocalDate.now().minusYears(22), Grade.COLLEGE_1);
        insertGroupWithMembers(actor, List.of(member));      // stranger 不在组
        sanctionService.impose(stranger, VolunteerSanction.SOURCE_REWARD_PUNISH, 90_002L,
                SanctionScope.ACTIVITY, 7);

        Long aid = insertActivity(a -> a.setNeedAudit(0));
        Long slot = insertSlot(aid, A_START, A_START.plusHours(2));
        ProxyEnrollDTO dto = new ProxyEnrollDTO();
        dto.setVolunteerIds(List.of(stranger));
        dto.setSlotIds(List.of(slot));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> enrollmentService.proxyEnroll(aid, dto, actor));
        assertFalse(ex.getMessage().contains("限制参加活动"),
                "不同组就不该看到对方的处分信息，实际：" + ex.getMessage());
        assertFalse(ex.getMessage().contains("自动解除"),
                "解除时间尤其不能漏出去，实际：" + ex.getMessage());
    }

    @Test
    void proxyEnroll_targetNotInGroup_rejectedRollsBackAll() {
        Long actor = insertVolunteer(Gender.MALE, LocalDate.now().minusYears(22), Grade.COLLEGE_1);
        Long inGroup = insertVolunteer(Gender.MALE, LocalDate.now().minusYears(22), Grade.COLLEGE_1);
        Long stranger = insertVolunteer(Gender.MALE, LocalDate.now().minusYears(22), Grade.COLLEGE_1);
        insertGroupWithMembers(actor, List.of(inGroup));   // stranger 不在组

        Long aid = insertActivity(a -> a.setNeedAudit(0));
        Long slot = insertSlot(aid, A_START, A_START.plusHours(2));

        ProxyEnrollDTO dto = new ProxyEnrollDTO();
        dto.setVolunteerIds(List.of(inGroup, stranger));
        dto.setSlotIds(List.of(slot));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> enrollmentService.proxyEnroll(aid, dto, actor));
        assertTrue(ex.getMessage().contains("同一小组"));

        // 整批回滚：组内成员也没成功落库
        Long count = enrollmentMapper.selectCount(Wrappers.<ActivityEnrollment>lambdaQuery()
                .eq(ActivityEnrollment::getActivityId, aid)
                .eq(ActivityEnrollment::getVolunteerId, inGroup));
        assertEquals(0L, count, "任一 target 校验失败应整批回滚");
    }

    @Test
    void proxyEnroll_actorWithoutGroup_rejected() {
        Long actor = insertVolunteer(Gender.MALE, LocalDate.now().minusYears(22), Grade.COLLEGE_1);
        Long target = insertVolunteer(Gender.MALE, LocalDate.now().minusYears(22), Grade.COLLEGE_1);
        // actor 不属于任何小组

        Long aid = insertActivity(a -> a.setNeedAudit(0));
        Long slot = insertSlot(aid, A_START, A_START.plusHours(2));

        ProxyEnrollDTO dto = new ProxyEnrollDTO();
        dto.setVolunteerIds(List.of(target));
        dto.setSlotIds(List.of(slot));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> enrollmentService.proxyEnroll(aid, dto, actor));
        assertTrue(ex.getMessage().contains("尚未加入任何小组"));
    }

    // ---------- helpers ----------

    private interface ActivityConfigurer {
        void apply(Activity a);
    }

    /** XH54：游客（没实名注册）不是志愿者，自己报不了名。 */
    @Test
    void enroll_guest_rejected() {
        Long guest = insertGuest();
        Long aid = insertActivity(a -> a.setNeedAudit(0));
        Long slot = insertSlot(aid, A_START, A_START.plusHours(2));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> enrollmentService.enroll(aid, List.of(slot), guest));

        assertEquals("请先完成志愿者注册再报名", ex.getMessage());
        assertEquals(0, enrollmentCount(aid, guest));
    }

    /** XH54：别人也不能替游客报名；一批里有一个游客就整批不写，已实名的那个也不落库。 */
    @Test
    void proxyEnroll_guestTarget_rejectedRollsBackAll() {
        Long actor = insertVolunteer(Gender.MALE, LocalDate.now().minusYears(25), Grade.COLLEGE_1);
        Long member = insertVolunteer(Gender.MALE, LocalDate.now().minusYears(25), Grade.COLLEGE_1);
        Long guest = insertGuest();
        insertGroupWithMembers(actor, List.of(member, guest));
        Long aid = insertActivity(a -> a.setNeedAudit(0));
        Long slot = insertSlot(aid, A_START, A_START.plusHours(2));
        ProxyEnrollDTO dto = new ProxyEnrollDTO();
        dto.setVolunteerIds(List.of(member, guest));
        dto.setSlotIds(List.of(slot));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> enrollmentService.proxyEnroll(aid, dto, actor));

        assertTrue(ex.getMessage().contains("还没有注册成为志愿者"), ex.getMessage());
        assertEquals(0, enrollmentCount(aid, guest));
        assertEquals(0, enrollmentCount(aid, member));
    }

    /** XH54：后台手动录入能越过报名条件，但游客不是志愿者，不在可越的范围内；已实名的照常录入。 */
    @Test
    void manualEnroll_guestRejected_registeredStillAllowed() {
        Long guest = insertGuest();
        Long registered = insertVolunteer(Gender.MALE, LocalDate.now().minusYears(25), Grade.COLLEGE_1);
        Long aid = insertActivity(a -> a.setNeedAudit(0));
        Long slot = insertSlot(aid, A_START, A_START.plusHours(2));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> enrollmentService.manualEnroll(aid, guest, List.of(slot), 1L));

        assertEquals("该用户还没有注册成为志愿者，不能报名", ex.getMessage());
        assertEquals(0, enrollmentCount(aid, guest));
        assertEquals(1, enrollmentService.manualEnroll(aid, registered, List.of(slot), 1L));
    }

    private Long insertGuest() {
        Long id = insertVolunteer(Gender.MALE, LocalDate.now().minusYears(25), Grade.COLLEGE_1);
        volunteerMapper.update(null, Wrappers.<Volunteer>lambdaUpdate()
                .eq(Volunteer::getId, id)
                .set(Volunteer::getRegisterTime, null));
        return id;
    }

    private long enrollmentCount(Long activityId, Long volunteerId) {
        return enrollmentMapper.selectCount(Wrappers.<ActivityEnrollment>lambdaQuery()
                .eq(ActivityEnrollment::getActivityId, activityId)
                .eq(ActivityEnrollment::getVolunteerId, volunteerId));
    }

    private Long insertActivity(ActivityConfigurer configurer) {
        Activity a = new Activity();
        a.setTitle("报名测试活动_" + System.nanoTime());
        a.setStartTime(A_START);
        a.setEndTime(A_START.plusHours(8));
        a.setStatus(1);
        a.setNeedAudit(0);
        a.setMinProjects(0);
        a.setRequireMinJoinCount(0);
        configurer.apply(a);
        activityMapper.insert(a);
        a.setSerialNo(a.getId());
        activityMapper.updateById(a);
        return a.getId();
    }

    private Long insertSlot(Long activityId, LocalDateTime start, LocalDateTime end) {
        ActivitySlot slot = new ActivitySlot();
        slot.setActivityId(activityId);
        slot.setProjectName("项目_" + System.nanoTime());
        slot.setStartTime(start);
        slot.setEndTime(end);
        slot.setNeedCount(5);
        activitySlotMapper.insert(slot);
        return slot.getId();
    }

    private void setNeedCount(Long slotId, int needCount) {
        ActivitySlot slot = activitySlotMapper.selectById(slotId);
        slot.setNeedCount(needCount);
        activitySlotMapper.updateById(slot);
    }

    private Long newVolunteer() {
        return insertVolunteer(Gender.MALE, LocalDate.now().minusYears(25), Grade.COLLEGE_1);
    }

    private Long insertVolunteer(Gender gender, LocalDate birthday, Grade grade) {
        Volunteer v = new Volunteer();
        v.setOpenid("openid_" + System.nanoTime());
        v.setRealName("测试志愿者");
        v.setGender(gender);
        v.setBirthday(birthday);
        v.setGrade(grade);
        v.setStatus(0);
        v.setRegisterTime(LocalDateTime.now());
        volunteerMapper.insert(v);
        return v.getId();
    }

    /** 插入一条「秘书部已确认」的考勤行（计入 sumConfirmedMinutes），用于「已参加时长门槛」测试。 */
    private void insertConfirmedAttendance(Long volunteerId, int minutes) {
        Long histAid = insertActivity(a -> a.setNeedAudit(0));
        confirmParticipation(histAid, insertSlot(histAid, A_START, A_START.plusHours(2)), volunteerId, minutes);
    }

    private void confirmParticipation(Long histAid, Long slotId, Long volunteerId, int minutes) {
        ActivityAttendance att = new ActivityAttendance();
        att.setActivityId(histAid);
        att.setSlotId(slotId);
        att.setVolunteerId(volunteerId);
        att.setServiceMinutes(minutes);
        att.setSecretaryStatus(1);
        att.setPointsStatus(0);
        att.setPointsFactor(0);
        attendanceMapper.insert(att);
    }

    private void insertCheckIn(Long activityId, Long slotId, Long volunteerId) {
        insertAttendance(activityId, slotId, volunteerId, LocalDateTime.now());
    }

    private void insertAttendance(Long activityId, Long slotId, Long volunteerId, LocalDateTime checkInTime) {
        ActivityAttendance att = new ActivityAttendance();
        att.setActivityId(activityId);
        att.setSlotId(slotId);
        att.setVolunteerId(volunteerId);
        att.setCheckInTime(checkInTime);
        att.setServiceMinutes(0);
        att.setSecretaryStatus(0);
        att.setPointsStatus(0);
        att.setPointsFactor(0);
        attendanceMapper.insert(att);
    }

    /** 这个人在本活动还在册（待审核/已通过）的场次。 */
    private Set<Long> activeSlots(Long activityId, Long volunteerId) {
        return enrollmentMapper.selectList(Wrappers.<ActivityEnrollment>lambdaQuery()
                        .eq(ActivityEnrollment::getActivityId, activityId)
                        .eq(ActivityEnrollment::getVolunteerId, volunteerId)
                        .in(ActivityEnrollment::getStatus, 0, 1))
                .stream().map(ActivityEnrollment::getSlotId).collect(Collectors.toSet());
    }

    private void insertApprovedEnrollment(Long activityId, Long slotId, Long volunteerId) {
        ActivityEnrollment e = new ActivityEnrollment();
        e.setActivityId(activityId);
        e.setSlotId(slotId);
        e.setVolunteerId(volunteerId);
        e.setStatus(1);
        e.setEnrollTime(LocalDateTime.now());
        enrollmentMapper.insert(e);
    }

    /** 建一个 ACTIVE 小组：actor 为组长，其他人均为 ACTIVE 成员。返回 groupId。 */
    private Long insertGroupWithMembers(Long actorId, List<Long> otherMemberIds) {
        VolunteerGroup g = new VolunteerGroup();
        g.setGroupNo("G_" + System.nanoTime());
        g.setName("测试小组_" + System.nanoTime());
        g.setLeaderId(actorId);
        g.setStatus(1);
        groupMapper.insert(g);
        // 组长
        VolunteerGroupMember leader = new VolunteerGroupMember();
        leader.setGroupId(g.getId());
        leader.setVolunteerId(actorId);
        leader.setRole(1);
        leader.setStatus(1);
        leader.setApplyTime(LocalDateTime.now());
        leader.setAuditTime(LocalDateTime.now());
        groupMemberMapper.insert(leader);
        // 其他成员
        for (Long mid : otherMemberIds) {
            VolunteerGroupMember m = new VolunteerGroupMember();
            m.setGroupId(g.getId());
            m.setVolunteerId(mid);
            m.setRole(0);
            m.setStatus(1);
            m.setApplyTime(LocalDateTime.now());
            m.setAuditTime(LocalDateTime.now());
            groupMemberMapper.insert(m);
        }
        return g.getId();
    }

    private ActivityEnrollment latestEnrollment(Long activityId, Long volunteerId) {
        List<ActivityEnrollment> list = enrollmentMapper.selectList(Wrappers.<ActivityEnrollment>lambdaQuery()
                .eq(ActivityEnrollment::getActivityId, activityId)
                .eq(ActivityEnrollment::getVolunteerId, volunteerId)
                .orderByDesc(ActivityEnrollment::getId));
        return list.get(0);
    }
}
