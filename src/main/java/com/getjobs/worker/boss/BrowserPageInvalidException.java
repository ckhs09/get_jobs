package com.getjobs.worker.boss;

import com.getjobs.worker.manager.BrowserSessionClosedException;

/**
 * 当前页面已经不能继续执行业务操作。
 *
 * <p>与浏览器进程本身退出不同，这里页面可能仍然存在，但已经变成空白页、
 * Chrome 错误页、网络错误页、登录页或安全验证页。继续点击不仅没有意义，
 * 还可能把一次页面故障误处理成大量岗位跳过，因此必须终止整次任务。</p>
 */
public class BrowserPageInvalidException extends BrowserSessionClosedException {
    private final BossPageState.Status pageStatus;

    public BrowserPageInvalidException(String message) {
        super(message);
        this.pageStatus = null;
    }

    public BrowserPageInvalidException(String message, Throwable cause) {
        super(message, cause);
        this.pageStatus = null;
    }

    BrowserPageInvalidException(String message, BossPageState.Status pageStatus) {
        super(message);
        this.pageStatus = pageStatus;
    }

    BossPageState.Status pageStatus() {
        return pageStatus;
    }
}
