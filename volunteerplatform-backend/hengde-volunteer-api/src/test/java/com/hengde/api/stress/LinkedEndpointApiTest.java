package com.hengde.api.stress;

import cn.binarywang.wx.miniapp.api.WxMaService;
import cn.binarywang.wx.miniapp.api.WxMaUserService;
import cn.binarywang.wx.miniapp.bean.WxMaJscode2SessionResult;
import cn.hutool.core.util.CreditCodeUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hengde.api.HengdeVolunteerApplication;
import com.hengde.common.crypto.CryptoUtil;
import com.hengde.common.oss.FileStorageService;
import com.hengde.common.testsupport.RedisTestcontainersConfig;
import com.hengde.common.testsupport.TestcontainersConfig;
import com.hengde.common.utils.RedisUtil;
import com.hengde.donate.logistics.LogisticsPushClient;
import com.hengde.trade.gateway.PaymentGateway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 需要关联记录的接口。按业务流程创建、审核及撤销，不能把不存在的 ID、缺参数或无权限当成功。
 * 只用隔离容器，HTTP 经过应用的全部过滤器和事务。替身只接管第三方 SDK/网关。
 */
@Tag("stress")
@SpringBootTest(classes = HengdeVolunteerApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1", "hengde.auth.dev-login-enabled=true",
        "hengde.oss.enabled=false", "hengde.sms.enabled=false", "hengde.auth.realname-enabled=false",
        "hengde.auth.wework-group-enabled=false", "hengde.trade.wechat.enabled=false",
        "hengde.donate.logistics.push.callback-url=https://callback.invalid/test"})
@ActiveProfiles("test")
@Import({TestcontainersConfig.class, RedisTestcontainersConfig.class})
class LinkedEndpointApiTest {
    private static final AtomicLong SEQ = new AtomicLong(1000000);
    private static final String PW = "Localtest82";
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final byte[] PNG = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+kvYkAAAAASUVORK5CYII=");
    private static final byte[] PDF = "%PDF-1.4\n%%EOF".getBytes(StandardCharsets.US_ASCII);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient UPLOAD = HttpClient.newHttpClient();

    @MockitoSpyBean private FileStorageService storage;
    @MockitoBean private WxMaService wechat;
    @MockitoBean private PaymentGateway payment;
    @MockitoBean private LogisticsPushClient push;
    private JdbcTemplate db;
    private CryptoUtil crypto;
    private RedisUtil redis;
    private int port;
    private ApiStressClient http;
    private Actor admin, guest;

    @BeforeEach
    void setup(@Autowired JdbcTemplate jdbc,
               @Autowired CryptoUtil encryption,
               @Autowired RedisUtil cache,
               @Value("${local.server.port}") int localPort,
               @Value("${hengde.auth.super-admin-username:admin}") String user,
               @Value("${hengde.auth.super-admin-password:admin123}") String password) throws Exception {
        db = jdbc;
        crypto = encryption;
        redis = cache;
        port = localPort;
        http = new ApiStressClient(port);
        guest = new Actor(null, 0, null);
        admin = new Actor(http.adminLogin(user, password), 0, null);
        WxMaUserService users = mock(WxMaUserService.class);
        when(wechat.getUserService()).thenReturn(users);
        when(users.getSessionInfo(anyString())).thenAnswer(invocation -> {
            var session = new WxMaJscode2SessionResult();
            session.setOpenid("local-" + invocation.getArgument(0));
            return session;
        });
        when(push.enabled()).thenReturn(true);
        when(push.subscribe(anyString(), anyString(), any(), anyString(), anyString()))
                .thenReturn(new LogisticsPushClient.SubscribeResult(true, false, "200", "ok"));
        when(payment.enabled()).thenReturn(true);
        when(payment.prepay(anyString(), anyInt(), anyString(), anyString(), any()))
                .thenReturn(new PaymentGateway.PrepayResult("local", "test", "nonce", "123", "RSA"));
        when(payment.query(anyString())).thenReturn(PaymentGateway.QueryResult.notFound());
    }

    private static String next() { return Long.toString(SEQ.incrementAndGet()); }
    private static String phone() { return "1390" + next(); }
    private static Map<String, Object> body(Object... pairs) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) map.put((String) pairs[i], pairs[i + 1]);
        return map;
    }
    private long id(String sql, Object... args) {
        return db.queryForObject(sql, Long.class, args);
    }

    private final class Actor {
        final String token;
        final long id;
        final String phone;
        Actor(String token, long id, String phone) {
            this.token = token;
            this.id = id;
            this.phone = phone;
        }
        JsonNode call(String method, String path, Object data) {
            String label = method + " " + path.split("\\?")[0];
            var result = http.call(method, path, token, data, label);
            ApiStressClient.requireOk(result, label);
            return result.data();
        }
        JsonNode get(String path) { return call("GET", path, null); }
        JsonNode post(String path, Object... pairs) { return call("POST", path, payload(pairs)); }
        JsonNode put(String path, Object... pairs) { return call("PUT", path, payload(pairs)); }
        JsonNode patch(String path, Object... pairs) { return call("PATCH", path, payload(pairs)); }
        void delete(String path) { call("DELETE", path, null); }
        Object payload(Object[] values) {
            return values.length == 0 ? null : values.length == 1 ? values[0] : body(values);
        }
        void workbook(String path) throws Exception {
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api" + path))
                    .timeout(Duration.ofSeconds(30)).header("Authorization", token).GET().build();
            long start = System.nanoTime();
            var response = UPLOAD.send(request, HttpResponse.BodyHandlers.ofByteArray());
            long ms = (System.nanoTime() - start) / 1_000_000;
            assertEquals(200, response.statusCode(), path);
            assertTrue(response.headers().firstValue("Content-Type").orElse("").contains("spreadsheetml"), path);
            try (var book = org.apache.poi.ss.usermodel.WorkbookFactory.create(
                    new java.io.ByteArrayInputStream(response.body()))) {
                assertNotNull(book.getSheetAt(0).getRow(0), path);
            }
            if (Boolean.getBoolean("latency.record")) {
                System.out.printf("API_XLSX %s http=%d ms=%d%n",
                        response.headers().firstValue("X-Trace-Id").orElseThrow(), response.statusCode(), ms);
            }
        }

        JsonNode upload(String path, String filename, byte[] bytes) throws Exception {
            String boundary = "test" + next();
            String field = path.startsWith("/a/honor/certificates/batch") ? "files" : "file";
            var parts = new ByteArrayOutputStream();
            parts.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + field
                    + "\"; filename=\"" + filename + "\"\r\nContent-Type: application/octet-stream\r\n\r\n")
                    .getBytes(StandardCharsets.UTF_8));
            parts.write(bytes);
            parts.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api" + path))
                    .timeout(Duration.ofSeconds(30)).header("Authorization", token)
                    .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(parts.toByteArray())).build();
            long start = System.nanoTime();
            var response = UPLOAD.send(request, HttpResponse.BodyHandlers.ofString());
            long ms = (System.nanoTime() - start) / 1_000_000;
            var json = JSON.readTree(response.body());
            if (Boolean.getBoolean("latency.record")) {
                System.out.printf("API_RESULT %s http=%d code=%d ms=%d%n",
                        response.headers().firstValue("X-Trace-Id").orElseThrow(),
                        response.statusCode(), json.path("code").asInt(), ms);
            }
            assertEquals(200, response.statusCode(), path + " " + json.path("message"));
            assertEquals(200, json.path("code").asInt(), path + " " + json.path("message"));
            return json.path("data");
        }
    }

    private Actor member() {
        String key = "member" + next();
        String token = http.devLogin(key);
        String phone = phone();
        db.update("UPDATE volunteer SET phone=?,phone_hash=? WHERE openid=?",
                crypto.encrypt(phone), crypto.hashPhone(phone), "dev:" + key);
        return new Actor(token, id("SELECT id FROM volunteer WHERE openid=?", "dev:" + key), phone);
    }

    private String sms(String role, String phone, String scene) {
        guest.post("/" + role + "/auth/sms/codes", "phone", phone, "scene", scene);
        return redis.get("sms:code:" + scene + ":" + phone).toString();
    }

    private Actor subAccount(String department) {
        String name = "staff" + next(), phone = phone();
        long id = admin.post("/a/organization/sub-accounts", "username", name, "realName", "测试员",
                "password", PW, "phone", phone, "department", department).asLong();
        return new Actor(http.adminLogin(name, PW), id, phone);
    }

    @Test
    void publicity() {
        Actor v = member();
        String base = "/a/publicity/";
        var notice = body("title", "公告", "content", "正文", "status", 1);
        long id = admin.post(base + "announcements", notice).asLong();
        admin.put(base + "announcements/" + id, notice);
        v.get("/v/publicity/announcements/" + id);
        admin.delete(base + "announcements/" + id);
        var banner = body("title", "轮播", "imageUrl", "https://asset.invalid/cover.png", "status", 1);
        String b = base + "banners/" + admin.post(base + "banners", banner).asLong();
        admin.put(b, banner);
        admin.patch(b + "/sort", "sort", 3);
        admin.delete(b);
        String f = base + "files/" + admin.post(base + "files", "fileName", "公示.pdf",
                "fileUrl", "https://asset.invalid/notice.pdf", "fileType", "pdf", "fileSize", 512).asLong();
        admin.patch(f + "/access", "downloadable", 1);
        admin.delete(f);
    }

    @Test
    void complaintsAndProfile() throws Exception {
        Actor v = member();
        long complaint = v.post("/v/data/complaints", "type", 1, "category", 1, "content", "活动集合点未标识").asLong();
        String path = "/a/data/complaints/" + complaint;
        admin.post(path + "/accept");
        admin.post(path + "/notes", "content", "内部交办");
        admin.get("/a/user/center-contents/insurance");
        v.patch("/v/user/profile", "nickName", "测试" + next());
        long address = v.post("/v/user/addresses", "recvName", "测试员", "recvPhone", v.phone,
                "region", "广东省湛江市雷州市", "detail", "路一号").asLong();
        v.post("/v/user/addresses/" + address + "/top");
        v.delete("/v/user/addresses/" + address + "/top");
        String sign = v.upload("/v/files/profile-image?dir=signature", "sign.png", PNG).get("url").asText();
        v.put("/v/user/pad-signature", "url", sign);
        v.delete("/v/user/pad-signature");
        v.post("/v/user/deactivation", "smsCode", sms("v", v.phone, "account-deactivate"));
        assertEquals(401, http.delete("/v/user/deactivation", v.token, "失效会话").http());
        // 申请后立即下线，重登会自动撤销。单独构造仍有登录态的冷静期记录测显式撤销。
        Actor pending = member();
        db.update("UPDATE volunteer SET deactivate_request_time=NOW(),deactivate_effective_time=NOW()+INTERVAL 7 DAY WHERE id=?", pending.id);
        pending.delete("/v/user/deactivation");
        assertFalse(pending.get("/v/user/deactivation").path("pending").asBoolean());
    }

    @Test
    void manageVolunteer() {
        Actor v = member();
        String path = "/a/user/volunteers/" + v.id;
        admin.get(path);
        admin.put(path, "realName", "测试员", "phone", v.phone, "gender", 1, "political", 1,
                "emergencyContactName", "家人", "emergencyContactPhone", phone());
        admin.post(path + "/password/reset");
        admin.patch(path + "/status", "status", 1);
        admin.delete(path);
    }

    @Test
    void wechatAndRegistration() throws Exception {
        String phone = phone();
        var token = guest.post("/v/auth/login/wechat", "code", "code" + next()).get("token").asText();
        Actor v = new Actor(token, 0, phone);
        guest.get("/v/auth/wechat/group-membership?phone=" + phone);
        String sign = v.upload("/v/files/profile-image?dir=signature", "sign.png", PNG).get("url").asText();
        v.post("/v/auth/register", "realName", "测试员", "phone", phone, "smsCode", sms("v", phone, "register"),
                "signatureUrl", sign, "politicalStatus", 1, "idCardNo", "11010519491231002X");
    }

    @Test
    void passwordsAndPhone() {
        Actor v = member();
        v.put("/v/auth/password", "newPassword", PW);
        v.post("/v/auth/logout");
        guest.put("/v/auth/password/reset", "phone", v.phone, "smsCode",
                sms("v", v.phone, "volunteer-password-reset"), "newPassword", PW + "x");
        String token = guest.post("/v/auth/login/password", "phone", v.phone, "password", PW + "x").get("token").asText();
        String phone = phone();
        new Actor(token, v.id, v.phone).put("/v/user/phone", "phone", phone, "smsCode",
                sms("v", phone, "change-phone"), "oldSmsCode", sms("v", v.phone, "change-phone"));
    }

    @Test
    void subAccounts() {
        Actor staff = subAccount("组织部");
        String path = "/a/organization/sub-accounts/" + staff.id;
        admin.get(path);
        admin.put(path, "realName", "测试员乙", "phone", staff.phone, "department", "秘书部");
        staff.put("/a/auth/password", "oldPassword", PW, "newPassword", PW + "b");
        staff.post("/a/auth/logout");
        guest.put("/a/auth/password/reset", "phone", staff.phone, "smsCode",
                sms("a", staff.phone, "reset-password"), "newPassword", PW + "c");
        admin.post(path + "/password/reset", "newPassword", PW + "d");
        admin.delete(path);
    }

    @Test
    void vault() throws Exception {
        String base = "/a/system/vault/";
        long first = admin.post(base + "folders", "name", "文件甲" + next()).asLong();
        long second = admin.post(base + "folders", "name", "文件乙" + next()).asLong();
        String folder = base + "folders/" + first;
        admin.put(folder, "name", "文件丙" + next());
        subAccount("组织部");
        admin.post(folder + "/grants", "granteeType", 2, "department", "组织部", "canWrite", true);
        long grant = admin.get(folder + "/grants").get(0).get("id").asLong();
        admin.delete(base + "grants/" + grant);
        String url = admin.upload("/a/files/upload?dir=vault", "file.pdf", PDF).get("url").asText();
        long id = admin.post(base + "files", "name", "手册.pdf", "fileUrl", url, "fileSize", PDF.length,
                "folderId", first).asLong();
        String file = base + "files/" + id;
        admin.get(file + "/shares");
        admin.put(file + "/name?name=manual.pdf");
        admin.put(file + "/folder?folderId=" + second);
        admin.delete(file);
        admin.delete(folder);
        admin.delete(base + "folders/" + second);
    }

    @Test
    void social() {
        Actor author = member(), viewer = member();
        String a = "/a/social/", v = "/v/social/";
        long post = author.post(v + "posts", "content", "帖子正文").asLong();
        author.put(v + "posts/" + post, "content", "修改后的正文");
        viewer.post(v + "users/" + author.id + "/follow");
        viewer.delete(v + "users/" + author.id + "/follow");
        viewer.post(v + "posts/" + post + "/like");
        long interaction = author.get(v + "interactions").path("records").get(0).get("id").asLong();
        author.delete(v + "interactions/" + interaction);
        long report = viewer.post(v + "reports", "targetType", 1, "targetId", post, "reason", "检查").asLong();
        admin.post(a + "reports/" + report + "/dismiss", "note", "核实无误");
        admin.post(a + "posts/" + post + "/hide");
        admin.delete(a + "posts/" + post + "/hide");
        admin.delete(a + "posts/" + post);
        author.post(v + "blocks/" + viewer.id);
        author.delete(v + "blocks/" + viewer.id);
        Actor org = subAccount("组织部");
        admin.put("/a/organization/sub-accounts/" + org.id + "/permissions", "permissionIds",
                List.of(id("SELECT id FROM permission WHERE code='social:official'")));
        long official = org.post(a + "official-posts", "content", "部门公告").asLong();
        admin.get(a + "official-posts/" + official + "/comments");
    }

    @Test
    void reviewSettings() {
        String a = "/a/social/";
        admin.put(a + "review-setting", "levels", 1);
        Actor staff = subAccount("宣传部");
        admin.post(a + "reviewers", "level", 1, "adminUserId", staff.id);
        String word = "测试命中" + next();
        admin.post(a + "keywords", "word", word);
        long post = member().post("/v/social/posts", "content", word).asLong();
        admin.post(a + "reviews/" + post + "/reject", "reason", "测试退回");
        admin.delete(a + "keywords/" + id("SELECT id FROM social_keyword WHERE word=?", word));
        admin.delete(a + "reviewers/" + id("SELECT id FROM social_reviewer WHERE admin_user_id=?", staff.id));
    }

    private void credit(Actor user, int n) {
        admin.post("/a/activity/points/adjust", "volunteerId", user.id, "changeAmount", n,
                "reason", "测试余额", "requestId", "points" + next());
    }

    private long group(Actor owner) {
        credit(owner, 100);
        long group = owner.post("/v/organization/groups", "name", "小组" + next(), "description", "测试小组").asLong();
        admin.post("/a/organization/groups/applications/" + group + "/approve");
        return group;
    }

    private String join(Actor owner, Actor applicant, String path, String decision) {
        applicant.post(path + "/join");
        var applications = owner.get(path + "/join-applications");
        String membership = path + "/members/" + applications.get(0).get("id").asLong();
        owner.post(membership + "/" + decision);
        return membership;
    }

    @Test
    void groups() {
        Actor owner = member(), successor = member(), leaving = member();
        long group = group(owner);
        String path = "/v/organization/groups/" + group;
        String back = "/a/organization/groups/" + group;
        owner.get(path);
        join(owner, member(), path, "reject");
        String membership = join(owner, member(), path, "approve");
        owner.post(membership + "/admin");
        owner.delete(membership + "/admin");
        owner.delete(membership);
        join(owner, leaving, path, "approve");
        leaving.post(path + "/leave");
        join(owner, successor, path, "approve");
        owner.get(path + "/members");
        admin.get(back + "/members");
        admin.put(back + "/leader", "volunteerId", successor.id, "reason", "轮换");
        admin.get(back + "/leader-history");
        admin.delete(back);
    }

    @Test
    void groupImport() throws Exception {
        var bytes = new ByteArrayOutputStream();
        var row = new com.hengde.organization.biz.dto.GroupImportRow();
        row.setName("导入组" + next());
        row.setGroupNo(next());
        row.setLeaderId(member().id);
        row.setStatus(1);
        com.alibaba.excel.EasyExcel.write(bytes, row.getClass()).sheet().doWrite(List.of(row));
        var result = admin.upload("/a/organization/groups/import", "groups.xlsx", bytes.toByteArray());
        assertEquals(1, result.asInt(), result::toString);
    }

    @Test
    void squadsAndStructure() {
        Actor leader = member();
        String a = "/a/organization/", v = "/v/organization/";
        var squad = body("name", "分队" + next(), "type", "学校分队", "leaderId", leader.id, "memberLimit", 0, "status", 1);
        long sid = admin.post(a + "squads", squad).asLong();
        String path = "squads/" + sid;
        admin.put(a + path, squad);
        leader.get(v + path);
        for (int i = 0; i < 3; i++) {
            long pending = member().post(v + path + "/applications", "reason", "参与").asLong();
            String audit = "squads/applications/" + pending;
            if (i == 0) leader.post(v + audit + "/reject", "reason", "测试");
            if (i == 1) admin.post(a + audit + "/reject", "reason", "测试");
            if (i == 2) admin.post(a + audit + "/approve");
        }
        squad.put("name", "空分队" + next());
        squad.put("leaderId", member().id);
        admin.delete(a + "squads/" + admin.post(a + "squads", squad).asLong());
        long root = admin.get(a + "structure").get(0).get("id").asLong();
        String nodes = a + "structure/nodes";
        long node = admin.post(nodes, "parentId", root, "name", "组" + next()).asLong();
        admin.put(nodes + "/" + node, "parentId", root, "name", "新组" + next());
    }

    private void manager(Actor lead) {
        String base = "/a/organization/volunteers/" + lead.id;
        admin.put(base + "/manager-flag", "flag", 1);
        admin.put(base + "/permissions", "permissionIds",
                List.of(id("SELECT id FROM permission WHERE code='activity:publish'")));
    }

    @RepeatedTest(5)
    void managers() throws Exception {
        Actor lead = member();
        manager(lead);
        lead.upload("/v/files/upload?dir=activity", "cover.png", PNG);
        for (String decision : List.of("approve", "reject")) {
            long application = member().post("/v/organization/manager-applications", "reason", "希望参与",
                    "experience", "公益服务", "expectDepartment", "组织部").asLong();
            admin.post("/a/organization/manager-applications/" + application + "/" + decision, "reason", "审核");
        }
    }

    @Test
    void forms() throws Exception {
        String base = "/a/organization/forms";
        Actor v = member();
        var form = body("title", "服务调查" + next(), "questions", List.of(body("type", 1, "title",
                "意向", "options", List.of("植树", "助学"))));
        long fid = admin.post(base, form).asLong();
        String path = base + "/" + fid;
        admin.put(path, form);
        admin.delete(base + "/" + admin.post(path + "/copy").asLong());
        admin.post(path + "/publish");
        String front = "/v/organization/forms/" + fid;
        long q = v.get(front).get("questions").get(0).get("id").asLong();
        v.post(front + "/submissions", "answers", List.of(body("questionId", q, "value", "A")));
        v.get(front + "/submissions/mine");
        admin.workbook(path + "/submissions/export");
        admin.post(path + "/close");
    }

    @RepeatedTest(5)
    void exam() {
        String base = "/a/organization/exam-papers";
        Actor v = member();
        var paper = body("title", "考试" + next(), "passScore", 60, "qualificationMonths", 12,
                "questions", List.of(body("type", 1, "title", "选择", "score", 100, "answer", "A",
                        "options", List.of("准时", "迟到"))));
        long pid = admin.post(base, paper).asLong();
        String path = base + "/" + pid;
        admin.put(path, paper);
        admin.delete(base + "/" + admin.post(path + "/copy").asLong());
        admin.post(path + "/publish");
        var current = v.get("/v/organization/exams/current").get("paper");
        long q = current.get("questions").get(0).get("id").asLong();
        var attempt = v.post("/v/organization/exams/attempts", "paperId", pid,
                "answers", List.of(body("questionId", q, "value", "A")));
        admin.get("/a/organization/exam-attempts/" + attempt.get("id").asLong());
        admin.post(path + "/close");
    }

    private static String time(int days) { return LocalDateTime.now().plusDays(days).format(TIME); }

    @Test
    void donationCatalog() {
        String base = "/a/donate/";
        var org = body("name", "受赠学校" + next());
        String unit = base + "recipient-orgs/" + admin.post(base + "recipient-orgs", org).asLong();
        admin.put(unit, org);
        admin.delete(unit);
        var catalog = body("barcode", "9787020042494", "name", "图书", "itemType", 1);
        String book = base + "barcode-catalog/" + admin.post(base + "barcode-catalog", catalog).asLong();
        admin.put(book, catalog);
        admin.delete(book);
        var point = body("name", "自提点", "address", "测试地址");
        String pickup = base + "pickup-points/" + admin.post(base + "pickup-points", point).asLong();
        admin.put(pickup, point);
        admin.delete(pickup);
        admin.put(base + "exchange-rules", "content", "兑换说明");
    }

    @Test
    void coupons() {
        Actor v = member();
        String base = "/a/donate/coupons";
        var coupon = body("name", "抵扣券" + next(), "type", 2, "thresholdPoints", 20, "discountPoints", 10,
                "validStart", time(-1), "validEnd", time(30));
        long cid = admin.post(base, coupon).asLong();
        String path = base + "/" + cid;
        admin.get(path);
        admin.put(path, coupon);
        admin.post(path + "/grants", "requestId", "coupon" + next(), "volunteerIds", List.of(v.id));
        long grant = id("SELECT id FROM mall_coupon_grant WHERE coupon_id=? AND volunteer_id=?", cid, v.id);
        admin.post("/a/donate/coupon-grants/" + grant + "/revoke", "reason", "测试撤销");
        admin.patch(path + "/status?status=0");
    }

    private Map<String, Object> campaign() {
        return body("title", "捐书" + next(), "startTime", time(-1), "endTime", time(7),
                "recvPhone", "0759-1234567", "recvAddress", "雷州市测试路");
    }

    @RepeatedTest(5)
    void campaignLifeCycle() {
        String base = "/a/donate/book-campaigns";
        var form = campaign();
        String path = base + "/" + admin.post(base, form).asLong();
        admin.get(path);
        admin.put(path, form);
        admin.delete(path);
        String active = base + "/" + admin.post(base, campaign()).asLong();
        admin.post(active + "/publish");
        admin.post(active + "/end");
    }

    @Test
    void wishClaims() {
        Actor v = member();
        long org = admin.post("/a/donate/recipient-orgs", "name", "学校" + next()).asLong();
        long wish = admin.post("/a/donate/wishes", "title", "微心愿" + next(), "content", "希望收到一本书",
                "childName", "小明", "childGender", 1, "childAge", 8, "childSchool", "测试小学",
                "childGrade", "二年级", "reportOrgId", org).asLong();
        String path = "/a/donate/wishes/" + wish;
        String claim = "/v/donate/wishes/" + wish + "/claim";
        admin.post(path + "/take-down");
        admin.post(path + "/restore");
        v.post(claim);
        v.delete(claim);
        v.post(claim);
        admin.post(path + "/revoke-claim", "reason", "未寄出");
    }

    @Test
    void pairProjects() {
        Actor v = member();
        String base = "/a/donate/pair-projects";
        var form = body("title", "结对" + next(), "projectType", 1, "targetAmount", 1000);
        long pid = admin.post(base, form).asLong();
        String path = base + "/" + pid;
        admin.put(path, form);
        admin.delete(base + "/" + admin.post(base, form).asLong());
        admin.post(path + "/publish");
        String front = "/v/donate/pair-projects/" + pid;
        v.post(front + "/pairs", "amountType", 1, "amount", 200);
        v.delete(front + "/pairs");
        long update = admin.post(path + "/updates", "content", "结对进展").asLong();
        var page = v.get(front + "/updates");
        assertEquals(1, page.path("total").asLong());
        assertEquals(update, page.get("records").get(0).get("id").asLong());
        long other = admin.post(path + "/updates", "content", "第二次进展").asLong();
        assertEquals(2, v.get(front + "/updates?size=1").path("total").asLong());
        var empty = v.get(front + "/updates?page=3&size=1");
        assertTrue(empty.get("records").isEmpty());
        assertEquals(2, empty.path("total").asLong());
        admin.delete("/a/donate/pair-updates/" + other);
        admin.delete("/a/donate/pair-updates/" + update);
        long letter = admin.post(path + "/letters", "content", "写给大家的信").asLong();
        admin.delete("/a/donate/letters/" + letter);
        admin.post(path + "/end");
    }

    @Test
    void crowdProjects() {
        String base = "/a/donate/crowdfunds";
        var form = body("title", "众筹" + next(), "targetAmount", 5000);
        String path = base + "/" + admin.post(base, form).asLong();
        admin.get(path);
        admin.put(path, form);
        admin.delete(base + "/" + admin.post(base, form).asLong());
        admin.post(path + "/publish");
        admin.post(path + "/end");
    }

    private JsonNode ship(Actor donor, long campaign) {
        return donor.post("/v/donate/book-campaigns/" + campaign + "/shipments", "expressCode", "shunfeng",
                "expressNo", "SF" + next(), "items", List.of(body("name", "读物", "itemType", 1, "quantity", 2)));
    }

    @Test
    void shipping() {
        Actor v = member();
        String a = "/a/donate/";
        long campaign = admin.post(a + "book-campaigns", campaign()).asLong();
        admin.post(a + "book-campaigns/" + campaign + "/publish");
        v.delete("/v/donate/shipments/" + ship(v, campaign).get("id").asLong());
        JsonNode parcel = ship(v, campaign);
        String path = a + "shipments/" + parcel.get("id").asLong();
        admin.get(path);
        admin.get(path + "/track");
        db.update("UPDATE donate_shipment SET subscribe_status=3 WHERE id=?", parcel.get("id").asLong());
        admin.post(path + "/subscribe");
    }

    @Test
    void packing() {
        Actor v = member();
        String a = "/a/donate/";
        long campaign = admin.post(a + "book-campaigns", campaign()).asLong();
        admin.post(a + "book-campaigns/" + campaign + "/publish");
        JsonNode parcel = ship(v, campaign);
        long item = parcel.get("items").get(0).get("id").asLong();
        String path = a + "shipments/" + parcel.get("id").asLong();
        admin.post(path + "/arrive");
        admin.post(path + "/items", "name", "新增", "quantity", 1, "itemType", 1);
        var items = admin.get(path).get("items");
        for (var i : items) if (i.get("id").asLong() != item) admin.delete(a + "items/" + i.get("id").asLong());
        admin.post(path + "/check", "results", List.of(body("itemId", item, "qualified", true)));
        String code = admin.post(a + "items/" + item + "/barcode").get("exclusiveCode").asText();
        String box = a + "boxes/" + admin.post(a + "boxes", "campaignId", campaign).get("id").asLong();
        admin.get(box);
        admin.post(box + "/pack", "code", code);
        admin.post(box + "/unpack", "code", code);
    }

    private static Map<String, Object> goods() {
        return body("name", "保温杯" + next(), "specs", List.of(body("name", "标准", "points", 12, "stock", 12)));
    }

    @Test
    void mallGoods() {
        String base = "/a/donate/goods";
        String path = base + "/" + admin.post(base, goods()).asLong();
        admin.patch(path + "/display", "sort", 2, "hidden", 0);
        admin.post(path + "/submit");
        admin.post(path + "/reject", "reason", "补充说明");
        admin.delete(path);
    }

    @Test
    void mallOrders() {
        Actor v = member(), clerk = member();
        credit(v, 200);
        String a = "/a/donate/", orders = "/v/donate/orders";
        String path = a + "goods/" + admin.post(a + "goods", goods()).asLong();
        admin.post(path + "/submit");
        admin.post(path + "/approve");
        long spec = admin.get(path).get("specs").get(0).get("id").asLong();
        long oid = v.post(orders, "specId", spec).get("id").asLong();
        v.delete(orders + "/" + oid);
        oid = v.post(orders, "specId", spec).get("id").asLong();
        admin.post(a + "orders/" + oid + "/reject", "reason", "数量不足");
        oid = v.post(orders, "specId", spec).get("id").asLong();
        admin.post(a + "orders/" + oid + "/approve");
        long verifier = admin.post(a + "verifiers", "volunteerId", clerk.id).asLong();
        clerk.post(orders + "/verify", "code", v.get(orders + "/" + oid).get("pickupCode").asText());
        admin.delete(a + "verifiers/" + verifier);
        db.update("INSERT INTO volunteer_notification(volunteer_id,type,title,content,create_time) VALUES(?,1,'测试','待阅读',NOW())", v.id);
        var notes = v.get("/v/notifications").get("records");
        v.post("/v/notifications/" + notes.get(0).get("id").asLong() + "/read");
    }

    private Actor enterprise() {
        String name = "co" + next(), phone = phone();
        long company = admin.post("/a/enterprise/enterprises", "name", "企业" + next(), "username", name,
                "password", PW, "leaderPhone", phone, "leaderName", "企业负责人",
                "creditCode", CreditCodeUtil.randomCreditCode()).asLong();
        return new Actor(guest.post("/e/auth/login", "username", name, "password", PW).get("token").asText(), company, phone);
    }

    @Test
    void enterpriseRegistration() {
        String name = "co" + next(), phone = phone(), code = CreditCodeUtil.randomCreditCode();
        String company = "企业" + next();
        long eid = guest.post("/e/auth/register", "username", name, "password", PW, "name", company,
                "leaderPhone", phone, "leaderName", "负责人", "creditCode", code,
                "smsCode", sms("e", phone, "enterprise-register")).asLong();
        String back = "/a/enterprise/enterprises/" + eid;
        admin.get(back);
        admin.post(back + "/reject", "reason", "补充说明");
        Actor ent = new Actor(guest.post("/e/auth/login", "username", name, "password", PW).get("token").asText(), eid, phone);
        ent.put("/e/enterprise/profile", "name", company, "leaderName", "负责人", "creditCode", code, "intro", "重新提交");
        ent.post("/e/enterprise/profile/resubmit");
        admin.post(back + "/approve");
        ent.put("/e/auth/password", "oldPassword", PW, "newPassword", PW + "b");
        new Actor(guest.post("/e/auth/login", "username", name, "password", PW + "b").get("token").asText(), eid, phone)
                .post("/e/auth/logout");
        guest.put("/e/auth/password/reset", "phone", phone, "username", name, "newPassword", PW + "c",
                "smsCode", sms("e", phone, "enterprise-password-reset"));
    }

    @Test
    void companyGoods() {
        Actor ent = enterprise(), v = member();
        String base = "/e/donate/goods";
        long id = ent.post(base, goods()).asLong();
        String path = base + "/" + id;
        ent.get(path);
        ent.put(path, goods());
        ent.delete(base + "/" + ent.post(base, goods()).asLong());
        ent.post(path + "/submit");
        admin.post("/a/donate/goods/" + id + "/approve");
        ent.put(path + "/hidden?hidden=1");
        ent.put(path + "/hidden?hidden=0");
        long clerk = ent.post("/e/donate/verifiers", "phone", member().phone).asLong();
        ent.delete("/e/donate/verifiers/" + clerk);
        credit(v, 100);
        long spec = ent.get(path).get("specs").get(0).get("id").asLong();
        long oid = v.post("/v/donate/orders", "specId", spec).get("id").asLong();
        admin.post("/a/donate/orders/" + oid + "/approve");
        admin.post("/a/donate/orders/verify", "code", v.get("/v/donate/orders/" + oid).get("pickupCode").asText());
        long rating = v.post("/v/enterprise/enterprises/" + ent.id + "/reviews", "orderId", oid,
                "rating", 5, "content", "商品评价").asLong();
        admin.delete("/a/enterprise/reviews/" + rating);
        ent.post("/e/files/social-video/presign?extension=mp4&size=2048");
        admin.post("/a/files/social-video/presign?extension=mp4&size=2048");
    }

    private static final String ACTIVITIES = "/a/activity/activities";
    private static final String FRONT = "/v/activity/activities/";
    private static final String MANAGED = "/v/activity/managed-activities/";

    private static Map<String, Object> activity(int days, boolean audit) {
        LocalDate day = LocalDate.now().plusDays(days);
        String start = day + " 09:00:00", end = day + " 11:00:00";
        return body("title", "服务" + next(), "location", "书屋", "coverImageUrl", "https://example.invalid/test.png",
                "requirement", "准时", "startTime", start, "endTime", end,
                "needAudit", audit ? 1 : 0, "lat", 20.93, "lng", 110.12, "pointsBase", 2,
                "slots", List.of(body("projectName", "整理", "startTime", start, "endTime", end, "needCount", 20)));
    }

    private long slot(long aid) {
        return id("SELECT id FROM activity_slot WHERE activity_id=? AND is_deleted=0", aid);
    }

    @Test
    void activityEditing() {
        long aid = admin.post(ACTIVITIES, activity(2, false)).asLong();
        String path = ACTIVITIES + "/" + aid;
        admin.put(path, activity(3, false));
        long copy = admin.post(path + "/copy").asLong();
        admin.post(path + "/cancel?reason=test");
        admin.delete(ACTIVITIES + "/" + copy);
        admin.post(ACTIVITIES + "/recurring", "template", activity(2, false),
                "dates", List.of(LocalDate.now().plusDays(4).toString(), LocalDate.now().plusDays(5).toString()));
    }

    @Test
    void volunteerPublication() {
        Actor volunteer = member();
        manager(volunteer);
        for (String action : List.of("publish-approve", "publish-reject")) {
            long aid = volunteer.post("/v/activity/activities", activity(1, false)).asLong();
            String path = ACTIVITIES + "/" + aid;
            admin.get(path + "/review-detail");
            admin.post(path + "/" + action, "reason", "资料需要补充");
        }
    }

    @Test
    void messagesAndEnrollment() {
        Actor v = member(), leader = member();
        manager(leader);
        long aid = admin.post(ACTIVITIES, activity(2, true)).asLong();
        String a = ACTIVITIES + "/" + aid, front = FRONT + aid;
        long slot = slot(aid);
        long msg = v.post(front + "/messages", "content", "如何集合").asLong();
        v.get(front + "/messages");
        admin.get(a + "/messages");
        admin.delete("/a/activity/messages/" + msg);
        admin.get(a + "/enrollment-slots");
        v.post(front + "/enroll", "slotIds", List.of(slot));
        long enrollment = id("SELECT id FROM activity_enrollment WHERE activity_id=? AND volunteer_id=?", aid, v.id);
        admin.post("/a/activity/enrollments/" + enrollment + "/reject", "reason", "资料不全");
        Actor other = member();
        admin.post(a + "/enrollments", "volunteerId", other.id, "slotIds", List.of(slot));
        long recorded = id("SELECT id FROM activity_enrollment WHERE activity_id=? AND volunteer_id=?", aid, other.id);
        admin.delete("/a/activity/enrollments/" + recorded);
        long role = admin.post(a + "/leaders", "leaderType", 1, "refId", leader.id).asLong();
        admin.delete(a + "/leaders/" + role);
    }

    @Test
    void proxyEnrollment() {
        Actor owner = member(), v = member();
        long group = group(owner);
        join(owner, v, "/v/organization/groups/" + group, "approve");
        long aid = admin.post(ACTIVITIES, activity(1, false)).asLong();
        owner.post(FRONT + aid + "/proxy-enrollments", "volunteerIds", List.of(v.id), "slotIds", List.of(slot(aid)));
    }

    @Test
    void albums() throws Exception {
        String a = "/a/activity/";
        Actor v = member();
        admin.put(a + "album-rule", "enabled", true, "photosPerUnit", 2, "pointsPerUnit", 1, "maxPointsPerAlbum", 10);
        long aid = admin.post(ACTIVITIES, activity(1, false)).asLong();
        v.post(FRONT + aid + "/enroll", "slotIds", List.of(slot(aid)));
        long album = admin.post(a + "albums", "activityId", aid, "title", "活动相册").asLong();
        String path = "albums/" + album;
        String photo = v.upload("/v/files/album-photo", "photo.png", PNG).get("url").asText();
        long batch = v.post("/v/activity/" + path + "/photos", "photoUrls", List.of(photo),
                "syncSocial", false).asLong();
        v.get("/v/activity/" + path + "/batches");
        v.get("/v/activity/" + path + "/photos");
        admin.get(a + path + "/batches");
        admin.post(a + "album-batches/" + batch + "/reject", "reason", "重传");
        admin.post(a + path + "/photos", "photoUrls", List.of(photo), "syncSocial", false);
        admin.delete(a + "albums/" + admin.post(a + "albums", "title", "空相册").asLong());
    }

    @Test
    void backfill() {
        long aid = admin.post(ACTIVITIES + "/historical", activity(-5, false)).asLong();
        for (String action : List.of("approve", "reject")) {
            long request = admin.post(ACTIVITIES + "/" + aid + "/backfills",
                    "phone", member().phone, "slotId", slot(aid), "reason", "补录").asLong();
            admin.post("/a/activity/backfills/" + request + "/" + action, "reason", "审核");
        }
    }

    /** 通过正常流程报名，随后只在隔离库移动活动时间，避免用例等待一天。 */
    private long onSite(Actor leader, Actor... attendees) {
        manager(leader);
        long aid = admin.post(ACTIVITIES, activity(2, false)).asLong();
        long slot = slot(aid);
        admin.post(ACTIVITIES + "/" + aid + "/leaders", "leaderType", 1, "refId", leader.id);
        for (Actor attendee : attendees) {
            attendee.post(FRONT + aid + "/enroll", "slotIds", List.of(slot));
        }
        db.update("UPDATE activity SET start_time=?, end_time=? WHERE id=?",
                LocalDateTime.now().minusHours(2), LocalDateTime.now().plusHours(1), aid);
        db.update("UPDATE activity_slot SET start_time=?, end_time=? WHERE id=?",
                LocalDateTime.now().minusHours(2), LocalDateTime.now().plusHours(1), slot);
        leader.post(MANAGED + aid + "/start");
        for (Actor attendee : attendees) {
            attendee.post(FRONT + aid + "/check-in", "slotId", slot, "lat", 20.93, "lng", 110.12, "method", 1);
        }
        return aid;
    }

    private void endTime(long aid) {
        db.update("UPDATE activity SET end_time=? WHERE id=?", LocalDateTime.now().minusMinutes(1), aid);
        db.update("UPDATE activity_slot SET end_time=? WHERE activity_id=?", LocalDateTime.now().minusMinutes(1), aid);
        db.update("UPDATE activity_attendance SET check_in_time=? WHERE activity_id=?",
                LocalDateTime.now().minusMinutes(90), aid);
    }

    @Test
    void fieldWork() {
        Actor lead = member(), v = member(), second = member(), third = member();
        long aid = onSite(lead, v, second, third), slot = slot(aid);
        String managed = MANAGED + aid, front = FRONT + aid;
        v.get("/v/activity/my-activities/" + aid + "?slotId=" + slot);
        lead.get(managed);
        lead.get(managed + "/check-in-qr");
        lead.get(managed + "/check-out-qr");
        String row = managed + "/attendances/" + v.id;
        lead.patch(row, "slotId", slot, "attendStatus", 1);
        lead.patch(row + "/evaluation", "slotId", slot, "evaluation", "协作良好");
        long violation = lead.post(row + "/violations", "slotId", slot, "violationType", 1, "description", "迟到").asLong();
        lead.get(managed + "/violations");
        admin.post("/a/activity/violations/" + violation + "/reject", "reason", "复查");
        long other = admin.post(ACTIVITIES + "/" + aid + "/attendances/" + second.id + "/violations",
                "slotId", slot, "violationType", 0, "description", "现场纪律").asLong();
        admin.post("/a/activity/violations/" + other + "/approve");
        endTime(aid);
        v.post(front + "/check-out", "slotId", slot, "lat", 20.93, "lng", 110.12, "method", 1);
        lead.post(managed + "/check-outs", "slotId", slot, "volunteerIds", List.of(second.id));
        admin.post(ACTIVITIES + "/" + aid + "/check-outs", "slotId", slot, "volunteerIds", List.of(third.id));
        lead.post(managed + "/finish");
        lead.post(managed + "/summary", "summaryText", "服务圆满完成");
        v.post(front + "/confirm-home", "slotId", slot, "lat", 20.93, "lng", 110.12, "address", "测试地址");
        v.post(front + "/review", "slotId", slot, "activityScore", 5, "leaderScore", 5, "comment", "很好");
    }

    @Test
    void settlement() {
        Actor lead = member(), v = member();
        long aid = onSite(lead, v);
        endTime(aid);
        admin.post(ACTIVITIES + "/" + aid + "/check-outs", "slotId", slot(aid));
        lead.post(MANAGED + aid + "/finish");
        long attendance = id("SELECT id FROM activity_attendance WHERE activity_id=? AND volunteer_id=?", aid, v.id);
        String path = "/a/activity/attendances/" + attendance;
        admin.post(path + "/confirm");
        admin.post(path + "/points");
        for (String action : List.of("reject", "approve")) {
            long change = admin.post(path + "/changes", "changeType", 1, "reason", "签到修正",
                    "newValue", LocalDateTime.now().minusMinutes(80).withNano(0).toString()).asLong();
            admin.post("/a/activity/attendance-changes/" + change + "/" + action, "reason", "核对记录");
        }
    }

    private static final String HONOR = "/a/honor/";

    @Test
    void medalsAndModels() {
        String base = HONOR + "medals";
        var form = body("name", "志愿先锋", "conditionType", 0, "iconUrl", "https://example.invalid/medal.png");
        long medal = admin.post(base, form).asLong();
        String path = base + "/" + medal;
        admin.put(path, form);
        admin.put(path + "/sort?sort=1");
        admin.post(path + "/submit");
        admin.post(path + "/reject", "reason", "修改样式");
        admin.post(path + "/submit");
        admin.post(path + "/approve");
        admin.post(path + "/disable");
        admin.post(path + "/enable");
        admin.delete(base + "/" + admin.post(base, form).asLong());
        for (String action : List.of("reject", "approve")) {
            String grants = HONOR + "medal-grants";
            long id = admin.post(grants, "medalId", medal, "volunteerId", member().id, "reason", "授勋").asLong();
            admin.post(grants + "/" + id + "/" + action, "reason", "核实");
        }
        String models = HONOR + "role-models";
        var model = body("title", "服务榜样", "modelType", 1, "imageUrl", "https://example.invalid/head.png", "linkType", 0);
        String entry = models + "/" + admin.post(models, model).asLong();
        admin.put(entry, model);
        admin.put(entry + "/sort?sort=1");
        admin.put(entry + "/status?status=1");
        admin.delete(entry);
        admin.post(HONOR + "rankings/snapshots?periodType=1&periodKey=2025-01&force=true");
    }

    @Test
    void discipline() {
        Actor staff = subAccount("组织部"), v = member();
        admin.put("/a/organization/sub-accounts/" + staff.id + "/permissions", "permissionIds",
                List.of(id("SELECT id FROM permission WHERE code='honor:reward-punish'")));
        String base = HONOR + "reward-punishes";
        var form = body("volunteerId", v.id, "type", 2, "category", "违规", "title", "活动违规");
        long ticket = staff.post(base, form).asLong();
        admin.post(base + "/" + ticket + "/approve");
        admin.post(base + "/" + ticket + "/final-approve");
        admin.post(base + "/" + staff.post(base, form).asLong() + "/reject", "reason", "证据不足");
        v.post("/v/honor/reward-punishes/" + ticket + "/appeal", "reason", "复核");
        admin.post(base + "/" + ticket + "/appeal", "upheld", true, "result", "已核对");
    }

    @RepeatedTest(5)
    void certificates() throws Exception {
        Actor lead = member(), v = member();
        long aid = onSite(lead, v);
        endTime(aid);
        admin.post(ACTIVITIES + "/" + aid + "/check-outs", "slotId", slot(aid));
        lead.post(MANAGED + aid + "/finish");
        long attendance = id("SELECT id FROM activity_attendance WHERE activity_id=? AND volunteer_id=?", aid, v.id);
        admin.post("/a/activity/attendances/" + attendance + "/confirm");
        var out = new ByteArrayOutputStream();
        try (var pdf = new com.itextpdf.kernel.pdf.PdfDocument(new com.itextpdf.kernel.pdf.PdfWriter(out))) {
            pdf.addNewPage();
        }
        String templates = HONOR + "certificate-templates";
        String key = admin.upload(templates + "/file", "template.pdf", out.toByteArray()).asText();
        doReturn(out.toByteArray()).when(storage).download(key);
        var form = body("activityId", aid, "name", "活动样本", "fileKey", key, "enabled", 1);
        String template = templates + "/" + admin.post(templates, form).asLong();
        admin.put(template, form);
        String certs = HONOR + "certificates";
        admin.post(certs + "/reconcile?activityId=" + aid);
        long cid = id("SELECT id FROM honor_certificate WHERE activity_id=? AND volunteer_id=?", aid, v.id);
        String path = certs + "/" + cid, front = "/v/honor/certificates/" + cid;
        v.get(front + "/preview");
        v.get(front + "/file");
        admin.get(path + "/file");
        admin.post(path + "/re-render");
        admin.call("DELETE", path, body("reason", "核对后恢复"));
        admin.post(path + "/restore");
        var result = admin.upload(certs + "/batch?activityId=" + aid + "&slotId=" + slot(aid),
                v.phone + ".pdf", out.toByteArray());
        assertEquals(1, result.path("succeeded").asInt(), result.toString());
        admin.delete(template);
    }

    @Test
    void pairPayments() {
        Actor v = member();
        String base = "/a/donate/pair-projects";
        long pid = admin.post(base, "title", "助学" + next(), "projectType", 1, "targetAmount", 1000).asLong();
        admin.post(base + "/" + pid + "/publish");
        String front = "/v/donate/pair-projects/" + pid;
        long pair = v.post(front + "/pairs", "amountType", 2).get("id").asLong();
        admin.post("/a/donate/pairs/" + pair + "/establish");
        v.post(front + "/donations", "code", next());
        long id = admin.post(HONOR + "certificates/pairs/" + pair).asLong();
        assertEquals(id, admin.post(HONOR + "certificates/donations/pair/" + pair).asLong());
    }

    @Test
    void mallPayment() {
        Actor v = member();
        credit(v, 200);
        String base = "/a/donate/goods";
        long gid = admin.post(base, "name", "商品", "specs", List.of(
                body("name", "标准", "points", 12, "stock", 12, "cashFen", 200))).asLong();
        String path = base + "/" + gid;
        admin.post(path + "/submit");
        admin.post(path + "/approve");
        long spec = admin.get(path).get("specs").get(0).get("id").asLong();
        long oid = v.post("/v/donate/orders", "specId", spec).get("id").asLong();
        v.post("/v/donate/orders/" + oid + "/pay", "code", next());
    }

    private String crowdfunding() {
        String base = "/a/donate/crowdfunds";
        long pid = admin.post(base, "title", "众筹" + next(), "targetAmount", 5000).asLong();
        admin.post(base + "/" + pid + "/publish");
        return "/v/donate/crowdfunds/" + pid + "/donations";
    }

    private static final String TRADES = "/a/trade/orders/";

    @Test
    void unpaid() {
        Actor v = member();
        String path = crowdfunding();
        var created = v.post(path, "code", next(), "amount", 20);
        String donation = "/v/donate/donations/" + created.get("donation").get("id").asLong();
        v.get(donation);
        v.post(donation + "/pay", "code", next());
        v.delete(donation);
        long trade = v.post(path, "code", next(), "amount", 20).get("prepay").get("tradeOrderId").asLong();
        admin.get(TRADES + trade);
        admin.post(TRADES + trade + "/close");
    }

    @RepeatedTest(5)
    void invoiceAndRefund() throws Exception {
        Actor v = member();
        String path = crowdfunding();
        for (boolean invoice : List.of(true, false)) {
            var form = body("amount", 20, "code", next());
            if (invoice) form.putAll(body("needInvoice", true, "invoiceTitle", "个人"));
            var created = v.post(path, form);
            long trade = created.get("prepay").get("tradeOrderId").asLong();
            long donation = created.get("donation").get("id").asLong();
            String order = TRADES + trade, back = "/a/donate/donations/" + donation;
            String no = admin.get(order).get("outTradeNo").asText();
            when(payment.query(no)).thenReturn(new PaymentGateway.QueryResult(
                    true, true, "tx" + next(), 2000, LocalDateTime.now(), "{}"));
            admin.post(order + "/query");
            if (invoice) {
                admin.post(back + "/invoice", "invoiceNo", next());
                admin.upload(back + "/invoice-file", "invoice.pdf", PDF);
                admin.get(back + "/invoice-file");
                v.get("/v/donate/donations/" + donation + "/invoice-file");
            } else {
                // 模拟渠道明确拒绝首次退款，先办业务退款，才能在收付页重试。
                when(payment.refund(eq(no), anyString(), eq(2000), eq(2000), anyString()))
                        .thenReturn(new PaymentGateway.RefundResult(null, false, "{}"),
                                new PaymentGateway.RefundResult("refund" + next(), true, "{}"));
                admin.post(back + "/refund", "reason", "捐款人申请");
                admin.post(order + "/refund", "reason", "渠道重试");
            }
        }
        String runs = "/a/trade/reconciliations";
        LocalDate today = LocalDate.now();
        long id = admin.post(runs + "?from=" + today + "T00:00:00&to=" + today.plusDays(1) + "T00:00:00")
                .get("id").asLong();
        admin.get(runs + "/" + id);
    }

    /** 与单张上传分开，测满批次写入及非空列表。 */
    @Test
    void fullAlbumBatches() throws Exception {
        Actor v = member();
        long aid = admin.post(ACTIVITIES, activity(1, false)).asLong();
        v.post(FRONT + aid + "/enroll", "slotIds", List.of(slot(aid)));
        long album = admin.post("/a/activity/albums", "activityId", aid, "title", "活动相册").asLong();
        String path = "/activity/albums/" + album;
        var urls = new java.util.ArrayList<String>();
        for (int i = 0; i < 50; i++) {
            urls.add(v.upload("/v/files/album-photo", "photo.png", PNG).get("url").asText());
        }
        assertEquals(50, urls.stream().distinct().count());
        for (int i = 0; i < Integer.getInteger("latency.album.samples", 3); i++) {
            for (Actor uploader : List.of(v, admin)) {
                String base = (uploader == v ? "/v" : "/a") + path;
                long batch = uploader.post(base + "/photos", "photoUrls", urls, "syncSocial", false).asLong();
                var row = uploader.get(base + "/batches?size=10").get("records").get(0);
                assertEquals(batch, row.get("id").asLong());
                assertEquals(50, row.get("remainingCount").asInt());
                assertEquals(JSON.valueToTree(urls.subList(0, 9)), row.get("previewUrls"));
            }
        }
    }

    @Test
    void homePlaceholder() {
        var data = member().get("/v/home");
        assertTrue(data == null || data.isNull(), "占位响应不应计作首页数据加载");
    }

    @Test
    void attachments() throws Exception {
        Actor v = member(), ent = enterprise();
        v.upload("/v/files/appeal-image", "proof.png", PNG);
        v.upload("/v/files/form-file", "cv.pdf", PDF);
        v.upload("/v/files/social-image", "story.png", PNG);
        ent.upload("/e/files/social-image", "story.png", PNG);
        ent.upload("/e/files/image", "head.png", PNG);
    }

    @Test
    void spreadsheets() throws Exception {
        String school = "学校" + next();
        admin.post("/a/donate/recipient-orgs", "name", school);
        var row = new com.hengde.donate.dto.WishDTOs.ImportRow();
        row.setTitle("心愿" + next());
        row.setChildName("小导");
        row.setChildAge(9);
        row.setReportOrgName(school);
        var bytes = new ByteArrayOutputStream();
        com.alibaba.excel.EasyExcel.write(bytes, row.getClass()).sheet("心愿").doWrite(List.of(row));
        assertEquals(1, admin.upload("/a/donate/wishes/import", "wishes.xlsx", bytes.toByteArray())
                .get("imported").asInt());
        long aid = admin.post(ACTIVITIES, activity(1, false)).asLong();
        member().post(FRONT + aid + "/enroll", "slotIds", List.of(slot(aid)));
        for (int i = 0; i < Integer.getInteger("latency.file.samples", 1); i++) {
            for (String path : List.of("/a/enterprise/enterprises/export", "/a/user/volunteers/export",
                    ACTIVITIES + "/" + aid + "/enrollments/export", "/a/donate/wishes/import-template",
                    "/a/donate/items/export", "/a/donate/wishes/export",
                    "/a/organization/manager-applications/export", "/a/organization/temp-leaders/export")) {
                admin.workbook(path);
            }
        }
    }
}
