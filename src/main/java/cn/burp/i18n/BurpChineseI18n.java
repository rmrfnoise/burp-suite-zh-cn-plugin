package cn.burp.i18n;

import burp.api.montoya.BurpExtension;
import burp.api.montoya.MontoyaApi;

/** Montoya 扩展入口。初始化失败时记录错误，避免干扰宿主运行。 */
public final class BurpChineseI18n implements BurpExtension {

    @Override
    public void initialize(MontoyaApi api) {
        try {
            api.extension().setName("Burp 简体中文");
        } catch (Throwable ignored) {
            // setName 不可用（旧版 Burp）不影响主流程
        }
        try {
            new Translator(api).start();
        } catch (Throwable t) {
            try {
                api.logging().logToError("[burp-suite-zh-cn-plugin] failed to start: " + t);
            } catch (Throwable ignored) {
                // 日志通道也不可用时彻底放弃
            }
        }
    }
}
