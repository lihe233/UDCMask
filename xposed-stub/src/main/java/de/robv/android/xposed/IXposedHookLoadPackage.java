package de.robv.android.xposed;

import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 编译期占位。运行时由 Xposed / LSPosed 框架提供真实实现，
 * 所以本模块只以 compileOnly 方式参与编译，不会被打进 APK。
 */
public interface IXposedHookLoadPackage {
    void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) throws Throwable;
}
