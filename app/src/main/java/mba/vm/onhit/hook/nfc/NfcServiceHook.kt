package mba.vm.onhit.hook.nfc

import android.app.Application
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import androidx.core.content.ContextCompat
import de.robv.android.xposed.XposedHelpers.findClass
import de.robv.android.xposed.XposedHelpers.getStaticObjectField
import io.github.kyuubiran.ezxhelper.core.finder.MethodFinder
import io.github.kyuubiran.ezxhelper.core.helper.ObjectHelper.`-Static`.objectHelper
import io.github.kyuubiran.ezxhelper.xposed.dsl.HookFactory.`-Static`.createHook
import mba.vm.onhit.BuildConfig
import mba.vm.onhit.Constant
import mba.vm.onhit.Constant.Companion.NFC_SERVICE_PACKAGE_NAME
import mba.vm.onhit.broadcast.NfcHookBroadcastReceiver
import mba.vm.onhit.hook.BaseHook
import mba.vm.onhit.hook.core.recorder.TagRecorder
import mba.vm.onhit.hook.core.tag.BaseFakeTag
import mba.vm.onhit.utils.LogUtils.logE
import mba.vm.onhit.utils.LogUtils.logI
import java.lang.reflect.Method

object NfcServiceHook : BaseHook() {
    private var isInitialized = false
    private val receiver: NfcHookBroadcastReceiver = NfcHookBroadcastReceiver()
    private lateinit var nfcApplication: Application
    private lateinit var nfcService: Any
    private lateinit var nfcServiceHandler: Handler
    private lateinit var nfcClassLoader: ClassLoader
    private lateinit var dispatchTagEndpoint: Method

    /**
     * 构造 Tag 代理时使用的接口列表。
     *
     * 不能硬编码 AOSP 的 `DeviceHost$TagEndpoint`：华为（EMUI）的 NFC 协议栈是 ST/NXP 的独立实现，
     * `dispatchTagEndpoint` 的形参类型是 `com.android.nfc.HwDeviceHost$TagEndpoint`，它与
     * `DeviceHost$TagEndpoint` 互不继承（两者都是独立接口），传错类型会在 Method.invoke 时抛
     * IllegalArgumentException。所以这里优先使用 dispatchTagEndpoint 的真实形参类型。
     */
    private var tagEndpointInterfaces: Array<Class<*>> = emptyArray()

    fun findAvailableClass(classLoader: ClassLoader, vararg classNames: String): Class<*>? {
        classNames.forEach { name ->
            runCatching {
                return findClass(name, classLoader)
            }.exceptionOrNull()?.let {
                logE("Cannot find $name: ${it.message}", it)
            }
        }
        logE("Unable to find class from: ${classNames.joinToString()}")
        return null
    }

    /** 从形参类型确定代理接口；形参不是接口时退回候选列表。 */
    private fun resolveEndpointInterfaces(candidates: List<Class<*>>): Array<Class<*>> {
        val paramType = dispatchTagEndpoint.parameterTypes?.firstOrNull { it != null && it.isInterface }
        if (paramType != null) return arrayOf(paramType)
        return candidates.distinctBy { it.name }.toTypedArray()
    }

    @Synchronized
    override fun init(classLoader: ClassLoader, packageName: String) {
        fun resolveNfcClass(targetName: String) = findAvailableClass(
            classLoader,
            "$packageName.$targetName",
            "$NFC_SERVICE_PACKAGE_NAME.$targetName",
        )
        if (isInitialized) return else isInitialized = true
        nfcClassLoader = classLoader
        // 只收集候选接口，不在这里 return —— 真正的接口类型要等拿到 dispatchTagEndpoint 后再定
        val endpointCandidates = listOfNotNull(
            resolveNfcClass($$"DeviceHost$TagEndpoint"),
            resolveNfcClass($$"HwDeviceHost$TagEndpoint"),
        ).distinctBy { it.name }
        val nfcApplicationClass = resolveNfcClass("NfcApplication") ?: return
        MethodFinder.fromClass(nfcApplicationClass)
            .filterByName("onCreate")
            .first()
            .createHook {
                after { params ->
                    nfcApplication = params.thisObject as? Application ?: run {
                        logE("Failed to get NfcApplication, hook Failed.")
                        return@after
                    }
                    nfcService = nfcApplication.objectHelper().getObjectOrNull("mNfcService")
                        ?: resolveNfcClass("NfcService")
                            ?.runCatching { getStaticObjectField(this, "sService") }?.getOrNull()
                        ?: run {
                            logE("Cannot get NFC Service now, Hook Failed. Is NFC Service Working?")
                            return@after
                        }
                    // 华为把 NfcService 派生为 StNfcService（IS_ST 为真时 nfc.node 是 /dev/st21nfc），
                    // mHandler 声明在父类 NfcService 里。ezxhelper 的 getObjectOrNull 内部用的
                    // getDeclaredField 只看运行时类、不向父类遍历，因此这里必须用 UntilSuperclass 版本。
                    nfcServiceHandler = nfcService.objectHelper()
                        .getObjectOrNullUntilSuperclass("mHandler") as? Handler ?: run {
                        logE("Cannot get NFC Service Handler, Hook Failed.")
                        return@after
                    }
                    dispatchTagEndpoint = MethodFinder.fromClass(nfcServiceHandler.javaClass)
                        .filterByName("dispatchTagEndpoint")
                        .firstOrNull() ?: run {
                        logE("Cannot find dispatchTagEndpoint Method, Hook Failed.")
                        return@after
                    }
                    tagEndpointInterfaces = resolveEndpointInterfaces(endpointCandidates)
                    if (tagEndpointInterfaces.isEmpty()) {
                        logE("Cannot resolve TagEndpoint interface, Hook Failed.")
                        return@after
                    }
                    logI("TagEndpoint interface: ${tagEndpointInterfaces.joinToString { it.name }}")
                    dispatchTagEndpoint.createHook {
                        before { param ->
                            TagRecorder.onTagEndpointDispatch(param.args[0])
                        }
                    }
                    if (BuildConfig.DEBUG) runCatching { nfcService.objectHelper().setObject("DBG", true) }
                    ContextCompat.registerReceiver(nfcApplication, receiver, IntentFilter().apply {
                        addAction(Constant.BROADCAST_TAG_EMULATOR_REQUEST)
                        addAction(Constant.BROADCAST_TOGGLE_TAG_RECORDER_REQUEST)
                        addAction(Constant.BROADCAST_TAG_RECORDER_STATE_REQUEST)
                        addAction(Constant.BROADCAST_RESTART_NFC_SERVICE)
                    }, ContextCompat.RECEIVER_EXPORTED)
                    logI("initialized successfully.")
                }
            }
    }

    fun sendBroadcast(intent: Intent) {
        if (!isInitialized) return
        nfcApplication.sendBroadcast(intent)
    }

    fun dispatchFakeTag(
        fakeTag: BaseFakeTag
    ) {
        if (!isInitialized) return
        if (tagEndpointInterfaces.isEmpty()) {
            logE("TagEndpoint interface not resolved, skip dispatch.")
            return
        }
        val targetClassLoader = tagEndpointInterfaces.firstOrNull()?.classLoader ?: nfcClassLoader
        logI("Try to dispatch { uid=${fakeTag.uid.toHexString()}, techList=${fakeTag.techList.contentToString()} }...")
        NfcDispatchManagerHook.databaseManager?.let {
            logI("Oplus Database Manager found, try to delete tag cache...")
            NfcDispatchManagerHook.deleteTagCache(fakeTag.uid)
        }
        val tag = fakeTag.makeEndpoint(targetClassLoader, tagEndpointInterfaces)
        // mReaderModeParams 同样声明在父类 NfcService 中，必须向父类查找
        val readerModeParams = nfcService.objectHelper()
            .getObjectOrNullUntilSuperclass("mReaderModeParams")
        nfcServiceHandler.post {
            runCatching {
                dispatchTagEndpoint.invoke(nfcServiceHandler, tag, readerModeParams)
            }.onFailure {
                logE("dispatchTagEndpoint invoke failed: ${it.message}", it)
            }
        }
    }
}
