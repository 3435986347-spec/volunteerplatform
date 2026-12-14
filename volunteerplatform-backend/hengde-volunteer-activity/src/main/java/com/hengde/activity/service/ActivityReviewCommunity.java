package com.hengde.activity.service;

import java.util.List;

/** 由社区模块实现。媒体校验和可选的发帖都在评价事务内完成。 */
public interface ActivityReviewCommunity {
    record Result(String mediaJson, Long postId) {}

    Result save(Long author, Long previousPostId, String title, String comment,
                List<String> images, String video, boolean sync);
}
