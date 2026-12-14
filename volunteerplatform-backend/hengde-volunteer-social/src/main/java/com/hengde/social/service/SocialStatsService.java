package com.hengde.social.service;

import com.hengde.social.constant.SocialCodes;
import com.hengde.social.constant.SocialGovCodes;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 社区的数据汇总口径（V4 数据汇总批，Row 79「社区数据（帖子总数、发帖人数、违规帖子数、违规人次）」+「举报数据」）。
 *
 * <p><b>口径收在这里，不外泄给 data 去拼条件</b>（与排行榜、看板同一条纪律）：
 * 「什么算一条帖子」「什么算违规」这些话只能由社区域说，散开就会在两个页面上显示两个数。</p>
 *
 * <p><b>违规帖子＝被审核驳回的 ∪ 被后台隐藏的</b>：这两样都是「人工判过它不该在」；
 * 命中关键词还没审完的<b>不算</b>——那只是排队，审完可能是通过。<b>违规人次按作者去重</b>（Row 79 原文是「违规人次」，
 * 一个人发十条违规帖是十条帖子、一个人）。</p>
 *
 * @author hengde
 */
@Service
public class SocialStatsService {

    private JdbcTemplate jdbc;

    @Autowired
    public void setJdbc(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record PostCounts(long posts, long posters, long violatingPosts, long violatingAuthors) {}
    public record ReportCounts(long reports, long valid, long invalid, long reporters, long bans) {}

    /** 一次扫描统计四项。官方和企业帖计入帖子数，人数只计志愿者。 */
    public PostCounts postCounts() {
        return jdbc.queryForObject("""
                SELECT COUNT(*), COUNT(DISTINCT volunteer_id),
                       COUNT(IF(violation, 1, NULL)), COUNT(DISTINCT IF(violation, volunteer_id, NULL))
                FROM (SELECT IF(author_type = ?, author_id, NULL) AS volunteer_id,
                             (review_status = ? OR admin_hidden = 1) AS violation
                      FROM social_post WHERE is_deleted = 0) posts
                """, (rs, row) -> new PostCounts(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4)),
                SocialCodes.AUTHOR_VOLUNTEER, SocialGovCodes.REVIEW_REJECTED);
    }

    /** 只计用户主动投诉的私聊工单。按条数统计成立与不成立，举报人跨来源去重。 */
    public ReportCounts reportCounts() {
        return jdbc.queryForObject("""
                SELECT COUNT(*), COUNT(IF(status = ?, 1, NULL)), COUNT(IF(status = ?, 1, NULL)),
                       COUNT(DISTINCT reporter_id), (SELECT COUNT(*) FROM social_ban)
                FROM (SELECT reporter_id, status FROM social_report
                      UNION ALL SELECT reporter_id, status FROM social_chat_report WHERE source = 1) reports
                """, (rs, row) -> new ReportCounts(rs.getLong(1), rs.getLong(2), rs.getLong(3),
                        rs.getLong(4), rs.getLong(5)),
                SocialGovCodes.REPORT_UPHELD, SocialGovCodes.REPORT_DISMISSED);
    }
}
