ALTER TABLE activity_attendance
    ADD COLUMN vol_media_urls JSON NULL COMMENT '志愿者评价图片或视频地址',
    ADD COLUMN vol_social_post_id BIGINT NULL COMMENT '评价同步的社区帖子';
