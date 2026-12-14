-- 以读者为起点查出对其屏蔽的作者。原唯一键以作者开头，继续约束每对关系唯一。
CREATE INDEX idx_block_target ON social_block (target_id, owner_id);
