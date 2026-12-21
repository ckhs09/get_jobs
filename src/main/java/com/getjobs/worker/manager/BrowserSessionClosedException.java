package com.getjobs.worker.manager;

/**
 * 浏览器会话已经不可恢复，本次自动化任务必须立即停止。
 *
 * <p>页面脚本超时仍可继续使用已加载内容；页面、上下文或浏览器关闭则不同，
 * 后续所有点击和查询都不可能成功。调用方必须明确区分这两种状态。</p>
 */
public class BrowserSessionClosedException extends RuntimeException {
    public BrowserSessionClosedException(String message) {
        super(message);
    }

    public BrowserSessionClosedException(String message, Throwable cause) {
        super(message, cause);
    }
}
