package mba.vm.onhit.hook.core.tag

import android.nfc.NdefMessage
import android.os.Bundle
import mba.vm.onhit.hook.core.emulator.FakeTagEndpointHandler
import mba.vm.onhit.hook.core.emulator.FakeTagSession
import mba.vm.onhit.model.TagTechSpec
import mba.vm.onhit.model.TagTechnology
import java.lang.reflect.Proxy

abstract class BaseFakeTag {

    abstract var uid: ByteArray

    abstract val technologies: List<TagTechSpec>

    open var ndef: NdefMessage? = null

    val techList: IntArray
        get() = TagTechnology.arrayOfTagTechnology(*technologies.map { it.tech }.toTypedArray())

    val techExtras: Array<Bundle>
        get() = technologies.map { it.extras }.toTypedArray()

    abstract fun init(uid: ByteArray?, bytes: ByteArray)

    open fun transceive(
        data: ByteArray,
        raw: Boolean,
        returnCode: IntArray
    ): ByteArray? = null

    /**
     * 构造 TagEndpoint 的动态代理。
     *
     * 接口列表由平台实际使用的 TagEndpoint 类型决定（见 NfcServiceHook）：AOSP 是
     * `DeviceHost$TagEndpoint`，华为 EMUI 是 `HwDeviceHost$TagEndpoint`，两者互不继承。
     */
    fun makeEndpoint(
        nfcClassloader: ClassLoader,
        tagEndpointInterfaces: Array<Class<*>>
    ): Any {
        require(tagEndpointInterfaces.isNotEmpty()) { "tagEndpointInterfaces must not be empty" }
        return Proxy.newProxyInstance(
            nfcClassloader,
            tagEndpointInterfaces,
            FakeTagEndpointHandler(this, FakeTagSession())
        )
    }

    companion object {
        fun create(type: TagType): BaseFakeTag = when (type) {
            TagType.MFC -> MifareClassic()
            TagType.NDEF -> Ndef()
            TagType.TRACE -> TraceReplay()
        }
    }
}
