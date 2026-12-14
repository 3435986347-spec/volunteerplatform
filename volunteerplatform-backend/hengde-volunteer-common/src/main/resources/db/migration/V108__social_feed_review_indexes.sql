-- 最新、官方按置顶时间和发布时间倒序。后半段覆盖帖子流总数查询需要的可见性字段。
-- 待审队列按命中关键词优先、发布时间正序，审核级次和作者类型在索引中筛选。
ALTER TABLE social_post
    ADD INDEX idx_post_feed (is_deleted, pinned, pin_time, create_time, id,
                             author_type, author_id, admin_hidden, review_status, keyword_hit, visibility),
    ADD INDEX idx_post_pending (review_status, is_deleted, keyword_hit DESC, create_time, id,
                                review_level, author_type);
