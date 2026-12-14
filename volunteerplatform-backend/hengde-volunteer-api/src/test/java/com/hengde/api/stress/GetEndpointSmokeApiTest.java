package com.hengde.api.stress;

import cn.hutool.core.util.CreditCodeUtil;
import com.hengde.api.HengdeVolunteerApplication;
import com.hengde.common.crypto.CryptoUtil;
import com.hengde.common.testsupport.RedisTestcontainersConfig;
import com.hengde.common.testsupport.TestcontainersConfig;
import com.hengde.social.service.HotRankService;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 全部 GET 端点在「空数据 / 不存在的 id / 没权限 / 没登录」下都不许报 500——走真实 HTTP，<b>必跑</b>。
 *
 * <p>起因是小程序侧 2026-10 的联调报告：一批接口在线上「GET 就 500」。查下来那是线上跑着 V4 之前的旧包
 * （端点根本不存在，而旧版异常处理把「路径不存在」也报成 500），不是代码缺陷——但报告提的要求是对的：
 * <b>无数据按契约返回空、无权限返回约定的拒绝，不能都落成 500</b>。服务层用例各测各的，证明不了这一条对
 * <b>所有</b>端点成立，这里从 Spring 自己的映射表里把端点枚举出来逐个打，新加的端点自动纳入。</p>
 *
 * <p>身份按前缀分：{@code /v} 用未登录、游客、已实名且验过手机号的志愿者；{@code /a} 用未登录、没有任何权限点的子账号、
 * 超管；{@code /e} 用未登录、正常状态的企业。路径变量一律填一个不存在的 id。400 / 401 / 403 / 404 都算合格——
 * 这里只钉「不是服务器错误」，各端点的业务语义由各自的用例负责。</p>
 *
 * <p>另有三条「部署上去的是不是新包」的探针（{@link #deployProbes_tellANewBuildFromAnOldOne}）：
 * 小程序侧照着它们就能在不登录的情况下判断线上版本，不必等后端看日志。</p>
 *
 * <p><b>需本机 Docker</b>（MySQL + Redis）。</p>
 *
 * @author hengde
 */
@SpringBootTest(classes = HengdeVolunteerApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "hengde.auth.dev-login-enabled=true")
@ActiveProfiles("test")
@Import({TestcontainersConfig.class, RedisTestcontainersConfig.class})
class GetEndpointSmokeApiTest {

    /** 小程序 2026-10-07 报告里在线上报 500 的接口——枚举结果里必须有它们，否则说明枚举本身出了问题。 */
    private static final List<String> REPORTED = List.of(
            "/v/data/complaints/mine",
            "/v/social/posts",
            "/v/organization/exams/current",
            "/v/organization/exams/attempts",
            "/v/organization/forms",
            "/v/activity/albums",
            "/v/activity/rosters",
            "/v/system/files",
            "/v/user/addresses",
            "/v/user/center-contents/{key}",
            "/v/user/notify-preferences");

    private static final String MISSING_ID = "999999999";

    @Value("${local.server.port}")
    private int port;
    @Value("${hengde.auth.super-admin-username:admin}")
    private String adminUser;
    @Value("${hengde.auth.super-admin-password:admin123}")
    private String adminPass;
    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping handlerMapping;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private CryptoUtil cryptoUtil;

    /** 显式运行的本地 HTTP 基准。首次与预热后分开，计入鉴权、数据库、序列化和回环传输。 */
    @Tag("stress")
    @Test
    void pageLatency(@Autowired HotRankService hot) {
        ApiStressClient client = new ApiStressClient(port);
        String admin = client.adminLogin(adminUser, adminPass);
        String reader = verifiedVolunteer(client, "latency-" + System.nanoTime());
        String writer = verifiedVolunteer(client, "author-" + System.nanoTime());
        long author = ok(client.get("/v/user/profile", writer, "资料")).data().get("no").asLong();
        String text = "社区加载测试".repeat(100);
        // 10,000 条历史帖，最近 300 条进入小时榜，避免空列表掩盖分页开销。
        jdbc.update("""
                INSERT INTO social_post (author_type, author_id, content, create_time)
                WITH RECURSIVE seq(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM seq WHERE n < 100)
                SELECT 1, ?, ?, NOW() FROM seq a CROSS JOIN seq b
                """, author, text);
        List<Long> ids = jdbc.queryForList(
                "SELECT id FROM social_post WHERE author_id=? AND author_type=1 ORDER BY id DESC LIMIT 300",
                Long.class, author);
        ids.forEach(hot::bumpView);
        String detail = "/v/social/posts/" + ids.get(0);
        Map<String, String> paths = new LinkedHashMap<>();
        for (String path : List.of("/v/social/posts?tab=hot&size=20", "/v/social/posts?tab=latest&size=20",
                detail, detail + "/comments?size=20", "/v/user/profile", "/v/publicity/announcements?size=2",
                "/v/publicity/banners", "/v/activity/activities?size=3", "/v/data/dashboard",
                "/v/notifications/unread-count", "/a/auth/me", "/a/data/dashboard",
                "/a/social/reviews?size=1", "/a/social/posts?size=20", "/a/data/summary")) {
            paths.put(path.replace(detail, "/v/social/posts/{id}"), path);
        }
        Map<String, String> tokens = new HashMap<>(Map.of("/a/", admin, "/v/", reader));
        String enterpriseTag = Long.toString(System.nanoTime(), 36);
        if (Boolean.getBoolean("latency.sweep")) {
            tokens.put("/e/", enterprise(client, admin, enterpriseTag));
            addReadScenarios(paths, client, admin, author);
        }
        int samples = Integer.getInteger("latency.samples", 30);
        assertTrue(samples > 0);
        for (var entry : paths.entrySet()) {
            String path = entry.getValue();
            String token = tokens.get(path.substring(0, 3));
            var first = measure("GET " + entry.getKey(), samples, () -> client.get(path, token, path));
            if (path.startsWith("/v/social/posts?tab=hot") || path.startsWith("/v/social/posts?tab=latest")) {
                assertEquals(20, first.data().path("records").size());
            }
        }
        if (!Boolean.getBoolean("latency.sweep")) return;

        // 有代表性的详情、关注流、官方流和写入。每次点赞和置顶都先恢复，避免基准只测到幂等分支。
        String user = "/v/social/users/" + author;
        ok(client.post(user + "/follow", reader, null, "关注"));
        for (String suffix : List.of("", "/followers", "/following", "/posts", "/comments")) {
            measure("GET /v/social/users/{id}" + suffix, samples, () -> client.get(user + suffix, reader, "作者"));
        }
        for (String tab : List.of("following", "official")) {
            String path = "/v/social/posts?tab=" + tab + "&size=20";
            measure("GET " + path, samples, () -> client.get(path, reader, tab));
        }
        String search = "/v/social/posts?tab=latest&keyword=abc&size=20";
        measure("GET " + search, samples, () -> client.get(search, reader, "搜索无匹配"));
        measure("POST /v/social/posts/{id}/like", samples, () -> {
            ok(client.delete(detail + "/like", reader, "取消点赞"));
            return client.post(detail + "/like", reader, null, "点赞");
        });
        measure("DELETE /v/social/posts/{id}/like", samples, () -> {
            ok(client.post(detail + "/like", reader, null, "点赞"));
            return client.delete(detail + "/like", reader, "取消点赞");
        });
        measure("POST /v/social/posts/{id}/share", samples, () -> client.post(detail + "/share", reader, null, "分享"));
        measure("POST /v/social/posts/{id}/comments", samples,
                () -> client.post(detail + "/comments", reader, Map.of("content", "加载测试"), "评论"));
        measure("GET /v/social/posts/{id}/comments?size=10", samples,
                () -> client.get(detail + "/comments?size=10", reader, "有评论"));
        String pin = "/a/social/posts/" + ids.get(0) + "/pin";
        measure("POST /a/social/posts/{id}/pin", samples, () -> {
            ok(client.delete(pin, admin, "取消置顶"));
            return client.post(pin, admin, null, "置顶");
        });
        measure("DELETE /a/social/posts/{id}/pin", samples, () -> {
            ok(client.post(pin, admin, null, "置顶"));
            return client.delete(pin, admin, "取消置顶");
        });
        measure("POST /a/system/page-views", samples, () -> client.post("/a/system/page-views", admin,
                Map.of("page", "帖子与评论", "path", "/socialPosts"), "切页上报"));
        // 登录放最后，不影响前面已经取得的会话。
        measure("POST /a/auth/login", samples, () -> client.post("/a/auth/login", null,
                Map.of("username", adminUser, "password", adminPass), "后台登录"));
        measure("POST /e/auth/login", samples, () -> client.post("/e/auth/login", null,
                Map.of("username", "smoke_" + enterpriseTag, "password", "pass1234"), "企业登录"));
    }

    private static ApiStressClient.Resp measure(String label, int samples, Supplier<ApiStressClient.Resp> request) {
        var first = request.get();
        ApiStressClient.requireOk(first, label);
        for (int i = 0; i < 4; i++) ApiStressClient.requireOk(request.get(), label);
        long[] times = new long[samples];
        int slow = 0;
        for (int i = 0; i < samples; i++) {
            var response = request.get();
            ApiStressClient.requireOk(response, label);
            times[i] = response.millis();
            if (times[i] >= 50) slow++;
        }
        java.util.Arrays.sort(times);
        System.out.printf("LATENCY %s first=%d p50=%d p95=%d max=%d >=50ms=%d/%d%n",
                label, first.millis(), times[(samples - 1) / 2],
                times[(int) Math.ceil(samples * .95) - 1], times[samples - 1], slow, samples);
        return first;
    }

    /** 只在 Testcontainers 内执行。扩展至三端列表，跳过占位、文件流、扫码和外部渠道。 */
    private void addReadScenarios(Map<String, String> paths, ApiStressClient c, String admin, long author) {
        long point = ok(c.post("/a/donate/pickup-points", admin,
                Map.of("name", "基准自提点", "address", "测试地址"), "自提点")).dataAsLong();
        long goods = ok(c.post("/a/donate/goods", admin, Map.of(
                "name", "基准商品", "allowPickup", 1, "pickupPointIds", List.of(point),
                "specs", List.of(Map.of("name", "标准", "points", 30, "stock", 10, "cashFen", 0))), "商品")).dataAsLong();
        String item = "/a/donate/goods/" + goods;
        ok(c.post(item + "/submit", admin, null, "提交审核"));
        ok(c.post(item + "/approve", admin, null, "审核通过"));
        long spec = ok(c.get(item, admin, "商品详情")).data().get("specs").get(0).get("id").asLong();
        for (String prefix : List.of("/a/donate/goods/", "/v/donate/goods/")) {
            paths.put(prefix + "{id}", prefix + goods);
            paths.put(prefix + "{id}/reviews", prefix + goods + "/reviews");
        }
        for (String path : getPatterns()) {
            if (!path.matches("/[vae]/[a-z0-9/-]+") || path.endsWith("/export")
                    || path.endsWith("/import-template") || path.equals("/v/home")
                    || path.contains("/wechat/") || path.contains("/volunteer-card")
                    || path.equals("/a/donate/scan")) continue;
            String query = switch (path) {
                case "/v/search" -> "?keyword=abc";
                case "/v/honor/rankings", "/a/honor/rankings" -> "?rankType=1&periodType=3";
                case "/a/activity/points", "/a/activity/points/records", "/a/honor/sanctions" -> "?volunteerId=" + author;
                case "/v/donate/reviews" -> "?goodsId=" + goods;
                case "/v/donate/coupons/usable" -> "?specId=" + spec;
                case "/v/honor/certificates/by-ref" -> "?bizRef=wish:1";
                default -> "";
            };
            paths.putIfAbsent(path, path + query);
        }
    }

    private static ApiStressClient.Resp ok(ApiStressClient.Resp response) {
        ApiStressClient.requireOk(response, "本地耗时基准");
        return response;
    }

    @Test
    void noGetEndpoint_answersWithAServerError() {
        ApiStressClient c = new ApiStressClient(port);
        String root = c.adminLogin(adminUser, adminPass);
        String tag = Long.toString(System.nanoTime(), 36);

        Map<String, Map<String, String>> personas = new LinkedHashMap<>();
        personas.put("/v/", personas("未登录", null, "游客", guest(c, "smoke-guest-" + tag),
                "已实名", verifiedVolunteer(c, "smoke-vol-" + tag)));
        personas.put("/a/", personas("未登录", null, "无权限子账号", noPermissionAdmin(c, root, "sm" + tag),
                "超管", root));
        personas.put("/e/", personas("未登录", null, "企业", enterprise(c, root, tag)));

        TreeSet<String> swept = new TreeSet<>();
        List<String> serverErrors = new ArrayList<>();
        int calls = 0;
        for (String pattern : getPatterns()) {
            String prefix = pattern.substring(0, 3);
            Map<String, String> who = personas.get(prefix);
            if (who == null) {
                continue;
            }
            swept.add(pattern);
            String url = pattern.replaceAll("\\{[^}]+}", MISSING_ID) + "?page=1&size=10";
            for (Map.Entry<String, String> p : who.entrySet()) {
                ApiStressClient.Resp r = c.get(url, p.getValue(), "GET " + pattern);
                calls++;
                if (r.http() >= 500 || r.code() >= 500) {
                    serverErrors.add(p.getKey() + "  GET " + url + "  → HTTP " + r.http() + " / code " + r.code()
                            + "  " + r.message());
                }
            }
        }

        for (String reported : REPORTED) {
            assertTrue(swept.contains(reported), "枚举里没有 " + reported + "——枚举方式坏了，这条用例就什么也没证明");
        }
        assertTrue(serverErrors.isEmpty(), serverErrors.size() + " 次调用报了服务器错误（共 " + calls + " 次）：\n"
                + String.join("\n", serverErrors));
    }

    /**
     * 不登录就能判断线上跑的是不是新包：
     * <ol>
     *   <li>不存在的路径是 404（旧包是 500——2026-09-19 之前路径不存在也落进兜底的 500）；</li>
     *   <li>志愿者证核验免登录（V4 志愿者证批），未知令牌回业务错误而不是「请先登录」；</li>
     *   <li>文件分享免登录（V4 系统治理批），未知令牌回业务错误而不是 500。</li>
     * </ol>
     * <p>以及最直接的一条：{@code /actuator/info} 报出构建版本、构建时间与数据库迁移版本号（旧包上这个端点不存在）。
     * 这个端点公网可达，所以同时钉住它<b>不带</b>连接串与口令。</p>
     */
    @Test
    void deployProbes_tellANewBuildFromAnOldOne() {
        ApiStressClient c = new ApiStressClient(port);
        String vol = verifiedVolunteer(c, "smoke-probe-" + Long.toString(System.nanoTime(), 36));

        ApiStressClient.Resp missing = c.get("/v/__no_such_endpoint__", vol, "不存在的路径");
        assertEquals(404, missing.http(), missing.toString());

        ApiStressClient.Resp card = c.get("/v/user/volunteer-cards/verify?token=probe", null, "志愿者证核验");
        assertNotEquals(401, card.http(), "核验必须免登录：" + card);
        assertTrue(card.http() < 500, card.toString());

        ApiStressClient.Resp share = c.get("/share/files/probe", null, "文件分享");
        assertTrue(share.http() < 500, share.toString());
        assertNotEquals(401, share.http(), share.toString());

        String info = c.rawGet("/actuator/info");
        String expected = jdbc.queryForObject("SELECT version FROM flyway_schema_history WHERE success = 1 "
                + "AND version IS NOT NULL ORDER BY installed_rank DESC LIMIT 1", String.class);
        assertTrue(info.contains("\"schemaVersion\":\"" + expected + "\""), "迁移版本号要报出来：" + info);
        assertTrue(info.contains("\"build\""), "构建版本与时间要报出来：" + info);
        for (String secret : List.of("jdbc:", "password", "secret", "access-key")) {
            assertTrue(!info.toLowerCase().contains(secret), "公网可达的端点不许带 " + secret + "：" + info);
        }
        // git 一节只在带 .git 的目录里打包时才有内容（否则是空的 {}）；有的话只许是提交号、提交时间、分支与 dirty——完整清单里有提交人邮箱与提交说明
        for (String key : List.of("\"user\"", "\"email\"", "\"message\"", "\"remote\"", "\"tags\"")) {
            assertTrue(!info.contains(key), "公网可达的端点不许带 git 的 " + key + "：" + info);
        }
    }

    // ---------------- helpers ----------------

    private List<String> getPatterns() {
        TreeSet<String> out = new TreeSet<>();
        for (RequestMappingInfo info : handlerMapping.getHandlerMethods().keySet()) {
            if (!info.getMethodsCondition().getMethods().contains(RequestMethod.GET)) {
                continue;
            }
            out.addAll(info.getPatternValues());
        }
        return new ArrayList<>(out);
    }

    private static Map<String, String> personas(String... nameTokenPairs) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < nameTokenPairs.length; i += 2) {
            m.put(nameTokenPairs[i], nameTokenPairs[i + 1]);
        }
        return m;
    }

    private static String guest(ApiStressClient c, String key) {
        ApiStressClient.Resp r = c.post("/v/auth/login/dev", null, Map.of("key", key, "registered", false), "游客登录");
        ApiStressClient.requireOk(r, "游客登录");
        return r.data().get("token").asText();
    }

    /** 已实名且绑了手机号：社区要求「已验手机号」才能看，开发登录造的身份没有手机号。 */
    private String verifiedVolunteer(ApiStressClient c, String key) {
        String token = c.devLogin(key);
        String phone = "136" + String.format("%08d", System.nanoTime() % 100_000_000L);
        jdbc.update("UPDATE volunteer SET phone = ?, phone_hash = ? WHERE openid = ?",
                cryptoUtil.encrypt(phone), cryptoUtil.hashPhone(phone), "dev:" + key);
        return token;
    }

    private static String noPermissionAdmin(ApiStressClient c, String root, String username) {
        ApiStressClient.Resp r = c.post("/a/organization/sub-accounts", root, Map.of("username", username,
                "password", "pass1234", "realName", "无权限测试", "department", "秘书部"), "建子账号");
        ApiStressClient.requireOk(r, "建子账号");
        return c.adminLogin(username, "pass1234");
    }

    private static String enterprise(ApiStressClient c, String root, String tag) {
        Map<String, Object> ent = new HashMap<>();
        ent.put("name", "冒烟企业-" + tag);
        ent.put("creditCode", CreditCodeUtil.randomCreditCode());
        ent.put("leaderName", "负责人");
        ent.put("leaderPhone", "158" + String.format("%08d", System.nanoTime() % 100_000_000L));
        ent.put("username", "smoke_" + tag);
        ent.put("password", "pass1234");
        ApiStressClient.requireOk(c.post("/a/enterprise/enterprises", root, ent, "后台建企业"), "后台建企业");
        ApiStressClient.Resp login = c.post("/e/auth/login", null,
                Map.of("username", "smoke_" + tag, "password", "pass1234"), "企业登录");
        ApiStressClient.requireOk(login, "企业登录");
        return login.data().get("token").asText();
    }
}
