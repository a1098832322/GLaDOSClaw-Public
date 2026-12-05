package com.zl.ai.gladosclaw.tools;

/**
 * 生成图落盘后登记归属（需求 §4.4）。
 *
 * <p>只声明生图链路真正需要的一步：把新文件的相对路径与归属身份登记到运行时共享的
 * 归属表里。之所以在这里放一个窄接口，而不是让 {@code tools} 直接依赖
 * {@code web.session.AttachmentOwnershipStore}：{@code web} 已经依赖 {@code tools}，
 * 反向再依赖会形成包级循环。生产实现仍是同一个
 * {@code AttachmentOwnershipStore} 实例，不引入第二张归属表。</p>
 */
public interface GeneratedImageOwnership {

    /**
     * 登记文件归属。
     *
     * @param relativePath 工作空间相对路径（{@code uploads/generated-images/...}）
     * @param owner        归属身份（可信 actorId）
     * @param originalName 展示用文件名
     */
    void record(String relativePath, String owner, String originalName);
}
