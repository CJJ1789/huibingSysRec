package com.micloop.app.daemon;

import android.content.AttributionSource;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.pm.PackageManager;
import android.os.Process;

/**
 * 把 Context 的 attribution（uid + 包名）改写成指定目标应用，仅用于 AudioRecord.Builder.setContext()。
 *
 * Android 10+ 的并发录音规则（AudioPolicyService::updateUidStates_l）只放行最上层 uid 及其同 uid
 * 的客户端；root(0)/shell(2000) 属于 service uid，会被当成 TOP 把目标应用的录音静音。
 * 因此 Root 下 MicChildMain 会先 setuid 到目标应用 uid，再补一个带目标包名的 attribution
 * Context，让权限 / AppOps 校验能解析到该应用；只 setuid 不带包名时 AudioRecord 会创建失败。
 */
final class TargetAttribution {

    private TargetAttribution() {
    }

    /** 取某个 uid 对应的第一个包名（AppOps 会校验包名确实属于这个 uid）。 */
    static String packageForUid(Context ctx, int uid) {
        if (ctx == null || uid <= 0) return null;
        try {
            PackageManager pm = ctx.getPackageManager();
            if (pm == null) return null;
            String[] pkgs = pm.getPackagesForUid(uid);
            if (pkgs != null && pkgs.length > 0 && pkgs[0] != null && pkgs[0].length() > 0) {
                return pkgs[0];
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** 构造一个 attribution 为 (uid, pkg) 的 Context，只用于 AudioRecord.Builder.setContext()。 */
    static Context wrap(Context base, int uid, String pkg) {
        AttributionSource source = new AttributionSource.Builder(uid)
                .setPackageName(pkg)
                .setPid(Process.myPid())
                .build();
        return new ForgedContext(base, source);
    }

    private static final class ForgedContext extends ContextWrapper {
        private final AttributionSource source;

        ForgedContext(Context base, AttributionSource source) {
            super(base);
            this.source = source;
        }

        @Override
        public AttributionSource getAttributionSource() {
            return source;
        }
    }
}