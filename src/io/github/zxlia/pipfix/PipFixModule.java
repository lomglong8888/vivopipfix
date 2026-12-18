package io.github.zxlia.pipfix;

import android.app.TaskInfo;
import android.content.ComponentName;
import android.util.Log;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

/**
 * 修复 vivo OriginOS 上与画中画（PiP）动画冲突的两类问题：
 *
 * <p>1. 播放视频时直接上滑回桌面，桌面会为已开启自动进入 PiP 的任务挑选一条专用的 PiP 动画，
 * 该动画与系统 PiP 转场并行驱动同一个任务图层，于是小窗跟着桌面一起被划出屏幕。
 * 本模块让桌面放弃这条专用动画（{@code FloatingUtil.isToPip} 返回 false）。
 *
 * <p>2. 应用已经处在 PiP 小窗时，从桌面点击它的图标，桌面仍会执行「图标展开」的开屏动画，
 * 同时系统也在把 PiP 小窗展开成全屏，两套动画叠在一起。模块在这种情况下跳过桌面的开屏动画，
 * 只保留系统原生的小窗展开动画。
 *
 * <p>不修改应用的 PiP 参数，不注入 SystemUI，也不干预多任务动画的目标列表。
 */
public class PipFixModule extends XposedModule {
    private static final String TAG = "VivoPipFix";
    private static final String LAUNCHER_PACKAGE = "com.bbk.launcher2";
    private static final String FLOATING_PACKAGE =
            "com.android.quickstep.gesture.otheractivity.floating.";
    private static final String FLOATING_UTIL = FLOATING_PACKAGE + "FloatingUtil";
    private static final String SWIPE_ANIMATOR = FLOATING_PACKAGE + "SwipePipToHomeAnimator";
    /** 桌面用它决定回桌面时是否走 PiP 专用动画 */
    private static final String DECISION_METHOD = "isToPip";
    /** 桌面内部另一处读取该判断结果的静态标志，必须与返回值保持一致 */
    private static final String APP_CAN_ENTER_PIP = "appCanEnterPip";
    /** 桌面图标点击时判断是否执行「图标展开」开屏动画的方法 */
    private static final String SHORTCUT_ICON = "com.bbk.launcher2.icon.ShortcutIcon";
    private static final int WINDOWING_MODE_PINNED = 2;

    private String mProcessName = "";

    private static volatile Object sActivityTaskManager;
    private static volatile Method sGetRootTaskInfo;
    private static volatile boolean sPipLookupResolved;

    @Override
    public void onModuleLoaded(XposedModuleInterface.ModuleLoadedParam param) {
        mProcessName = param.getProcessName();
    }

    @Override
    public void onPackageReady(XposedModuleInterface.PackageReadyParam param) {
        if (!LAUNCHER_PACKAGE.equals(param.getPackageName())
                || !LAUNCHER_PACKAGE.equals(mProcessName)) {
            return;
        }
        try {
            installLauncherFix(param.getClassLoader());
        } catch (Exception | LinkageError e) {
            // 桌面改版后可能找不到这些内部成员，此时保留系统原有行为，不影响桌面启动。
            Log.w(TAG, "无法加载回桌面 PiP 挂钩，保留原行为", e);
        }
    }

    private void installLauncherFix(ClassLoader classLoader) throws ClassNotFoundException,
            NoSuchFieldException, NoSuchMethodException {
        Class<?> floatingUtil = Class.forName(FLOATING_UTIL, false, classLoader);
        Class<?> swipeAnimator = Class.forName(SWIPE_ANIMATOR, false, classLoader);
        Method decision = findMethod(floatingUtil, DECISION_METHOD, 2);
        if (decision == null || decision.getReturnType() != boolean.class
                || !Modifier.isStatic(decision.getModifiers())) {
            Log.w(TAG, "未找到 vivo 回桌面 PiP 动画判断，保留原行为");
            return;
        }
        java.lang.reflect.Field appCanEnterPip = swipeAnimator.getDeclaredField(APP_CAN_ENTER_PIP);
        appCanEnterPip.setAccessible(true);
        hook(decision).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object result = chain.proceed();
                    if (!Boolean.TRUE.equals(result)) {
                        return result;
                    }
                    // 桌面后续动画还会读这个静态标志，必须与返回值一致。
                    appCanEnterPip.setBoolean(null, false);
                    Log.i(TAG, "跳过 vivo 回桌面 PiP 专用动画，交由系统完成入场");
                    return Boolean.FALSE;
                });
        Log.i(TAG, "回桌面 PiP 挂钩已加载");

        installIconLaunchFix(classLoader);
    }

    /**
     * 应用已经在 PiP 小窗时点击桌面图标，系统会把小窗展开成全屏；此时桌面若再执行
     * 「图标展开」开屏动画，两套动画就会重叠。这里让桌面放弃自己的开屏动画。
     */
    private void installIconLaunchFix(ClassLoader classLoader)
            throws ClassNotFoundException {
        Class<?> shortcutIcon = Class.forName(SHORTCUT_ICON, false, classLoader);
        Method canFastAnim = findIconFastAnimMethod(shortcutIcon);
        if (canFastAnim == null) {
            Log.w(TAG, "未找到桌面图标开屏动画判断，保留原行为");
            return;
        }
        Method getPackageNameMethod;
        try {
            getPackageNameMethod = canFastAnim.getParameterTypes()[1].getMethod("getPackageName");
        } catch (NoSuchMethodException e) {
            Log.w(TAG, "桌面图标开屏动画判断的参数已变化，保留原行为");
            return;
        }
        hook(canFastAnim).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    // 同任务场景桌面本来就不做开屏动画，无需处理。
                    if (!Boolean.TRUE.equals(chain.getArg(0))) {
                        String packageName = packageNameOf(chain.getArg(1), getPackageNameMethod);
                        if (packageName != null && isInPip(packageName)) {
                            Log.i(TAG, "检测到 " + packageName + " 已在画中画，跳过桌面图标开屏动画");
                            return Boolean.FALSE;
                        }
                    }
                    return chain.proceed();
                });
        Log.i(TAG, "桌面图标开屏动画挂钩已加载");
    }

    /**
     * 按签名查找桌面图标开屏动画判断：实例方法，返回 boolean，参数为 (boolean, 条目信息)。
     * 桌面混淆名会随版本变化（如 Q8 / R8），不能依赖固定方法名。
     */
    private static Method findIconFastAnimMethod(Class<?> type) {
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method method : c.getDeclaredMethods()) {
                if (method.isSynthetic() || Modifier.isStatic(method.getModifiers())
                        || method.getReturnType() != boolean.class
                        || method.getParameterCount() != 2) {
                    continue;
                }
                Class<?>[] parameterTypes = method.getParameterTypes();
                if (parameterTypes[0] != boolean.class) {
                    continue;
                }
                try {
                    parameterTypes[1].getMethod("getPackageName");
                    return method;
                } catch (NoSuchMethodException ignored) {
                    // 不是条目信息参数，继续查找。
                }
            }
        }
        return null;
    }

    private static String packageNameOf(Object itemInfo, Method getPackageNameMethod) {
        if (itemInfo == null) {
            return null;
        }
        try {
            return (String) getPackageNameMethod.invoke(itemInfo);
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    /** 判断给定包名是否正处在 PiP 小窗中。查询失败时保守返回 false。 */
    private static boolean isInPip(String packageName) {
        Method getRootTaskInfo = resolvePipLookup();
        Object activityTaskManager = sActivityTaskManager;
        if (getRootTaskInfo == null || activityTaskManager == null) {
            return false;
        }
        try {
            Object result = getRootTaskInfo.invoke(activityTaskManager,
                    WINDOWING_MODE_PINNED, 0);
            if (!(result instanceof TaskInfo)) {
                return false;
            }
            TaskInfo taskInfo = (TaskInfo) result;
            if (isPackage(taskInfo.topActivity, packageName)
                    || isPackage(taskInfo.baseActivity, packageName)) {
                return true;
            }
            try {
                Object childTasks = taskInfo.getClass().getField("childTasks").get(taskInfo);
                if (childTasks instanceof TaskInfo[]) {
                    for (TaskInfo childTask : (TaskInfo[]) childTasks) {
                        if (childTask != null && (isPackage(childTask.topActivity, packageName)
                                || isPackage(childTask.baseActivity, packageName))) {
                            return true;
                        }
                    }
                }
            } catch (ReflectiveOperationException | RuntimeException ignored) {
                // RootTaskInfo 结构变化时保持原有行为。
            }
            return false;
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.w(TAG, "读取 PiP 任务失败", e);
            return false;
        }
    }

    private static Method resolvePipLookup() {
        if (sPipLookupResolved) {
            return sGetRootTaskInfo;
        }
        synchronized (PipFixModule.class) {
            if (sPipLookupResolved) {
                return sGetRootTaskInfo;
            }
            sPipLookupResolved = true;
            try {
                Class<?> activityTaskManager =
                        Class.forName("android.app.ActivityTaskManager");
                Method getService = activityTaskManager.getMethod("getService");
                Object service = getService.invoke(null);
                if (service != null) {
                    Class<?> activityTaskManagerStub =
                            Class.forName("android.app.IActivityTaskManager");
                    Method getRootTaskInfo = activityTaskManagerStub
                            .getMethod("getRootTaskInfo", int.class, int.class);
                    sActivityTaskManager = service;
                    sGetRootTaskInfo = getRootTaskInfo;
                }
            } catch (ReflectiveOperationException | RuntimeException e) {
                Log.w(TAG, "无法读取画中画任务状态，保留原行为", e);
            }
            return sGetRootTaskInfo;
        }
    }

    private static boolean isPackage(ComponentName componentName, String packageName) {
        return componentName != null && packageName.equals(componentName.getPackageName());
    }

    /** 按名称与参数个数查找方法，跳过编译器生成的合成方法。 */
    private static Method findMethod(Class<?> type, String name, int parameterCount) {
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method method : c.getDeclaredMethods()) {
                if (method.getName().equals(name)
                        && method.getParameterCount() == parameterCount
                        && !method.isSynthetic()) {
                    return method;
                }
            }
        }
        return null;
    }
}
