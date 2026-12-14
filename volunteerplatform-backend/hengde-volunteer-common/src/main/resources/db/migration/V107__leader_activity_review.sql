ALTER TABLE activity_leader
    ADD COLUMN review_score TINYINT NULL COMMENT '负责人评价活动 1-5',
    ADD COLUMN review_comment VARCHAR(512) NULL COMMENT '负责人评价活动留言',
    ADD COLUMN review_media_urls JSON NULL COMMENT '负责人评价图片或视频地址',
    ADD COLUMN review_social_post_id BIGINT NULL COMMENT '负责人评价同步的社区帖子';
