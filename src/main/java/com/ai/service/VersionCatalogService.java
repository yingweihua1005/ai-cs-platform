package com.ai.service;

import com.ai.dto.ComponentView;
import com.ai.dto.VersionCatalog;
import com.ai.dto.VersionCatalog.Page;

/**
 * 版本中心只读接口。所有入口逐次复核普通租户身份，不携带跨请求状态。
 * @author ai-cs-platform
 */
public interface VersionCatalogService {
    /**
     * 查询普通运行版本。
     * @param key 组件键，可与摘要一起省略
     * @param digest 组件修订指纹
     * @param page 从一开始
     * @param size 每页大小
     * @return 引用了该修订的快照，未指定则返回全部可见快照
     */
    Page<VersionCatalog.Snapshot> snapshots(String key, String digest, int page, int size);

    /**
     * 查询组件历史。
     * @param key 可选逻辑键
     * @param page 从一开始
     * @param size 每页大小
     * @return 组件历史与反向引用数
     */
    Page<VersionCatalog.Revision> revisions(String key, int page, int size);

    /**
     * 对比两个静态版本。
     * @param id 排查快照
     * @param against 可选对照快照
     * @param key 从组件历史进入时精确定位的组件键
     * @param page 从一开始
     * @param size 每页大小
     * @return 装配清单或差异
     */
    VersionCatalog.Detail detail(long id, Long against, String key, int page, int size);

    /**
     * 读取受控组件正文。
     * @param id 排查快照
     * @param against 可选对照快照
     * @param key 逻辑键
     * @return 双侧可见且获正文授权后才能读取的内容
     */
    ComponentView content(long id, Long against, String key);

    /**
     * 读取版本的实际运行记录。
     * @param id 快照编号
     * @param key 可选组件键
     * @param used 只看使用了组件的轮次
     * @param page 从一开始
     * @param size 每页大小
     * @return 绑定记录，未封存不推断未调用
     */
    Page<VersionCatalog.Run> runs(long id, String key, boolean used, int page, int size);
}
