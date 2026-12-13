package io.github.originos.globalicons

import io.github.originos.globalicons.xposed.DexBytecodeScanner
import io.github.originos.globalicons.xposed.DexBytecodeScanner.DexScanQuery
import io.github.originos.globalicons.xposed.DexBytecodeScanner.FieldTraceRule
import io.github.originos.globalicons.xposed.LauncherSymbolResolver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class DexBytecodeScannerTest {

    @Test
    fun scansSyntheticDexForObfuscatedAnchorsFieldTracesStaticHoldersAndInterfaces() {
        val dex = buildSyntheticObfuscatedLauncherDex()
        val result = DexBytecodeScanner.scanDexBytes(
            dexFiles = listOf(dex),
            query = LauncherSymbolResolver.buildScanQuery()
        )

        val symbolMap = LauncherSymbolResolver.buildSymbolMap(result)

        // Obfuscated IconCache class & methods renamed away from u3.f / w / C / w0
        assertEquals("x9.IconCacheObf", symbolMap["icon_cache.cls"])
        assertEquals("clearMemObf", symbolMap["icon_cache.clear_mem"])
        assertEquals("clearDbObf", symbolMap["icon_cache.clear_db"])

        // Obfuscated TfColors renamed to z1.ThemeObf.colorsObf()[I
        assertEquals("z1.ThemeObf", symbolMap["tf.cls"])
        assertEquals("colorsObf", symbolMap["tf.method"])

        // Static field discovery by type (IconRedrawManager)
        assertEquals("h4.HolderObf#mgrField", symbolMap["aar.holders"])

        // Field trace after string (pagedViewToPreviewScale -> field scaleField)
        assertEquals("p2.FolderMetricsObf", symbolMap["d0.cls"])
        assertEquals("scaleField", symbolMap["d0.scale_f"])

        // Field trace after " : " inside util.q -> spanX & spanY fields
        assertEquals("sx", symbolMap["cell_span.x_f"])
        assertEquals("sy", symbolMap["cell_span.y_f"])

        // Interface method -> static zero-arg getter lookup
        assertEquals("t0.TransApiObf", symbolMap["app_trans.iface_cls"])
        assertEquals("h4.HolderObf", symbolMap["app_trans.getter_cls"])
        assertEquals("getTransApiObf", symbolMap["app_trans.getter_m"])

        // IconUtilities.getViewBitmap must win over Launcher.Utilities even when Utilities comes first in DEX
        assertEquals("f4.IconUtilsObf", symbolMap["icon_utils.cls"])
        assertEquals("getBmpObf", symbolMap["icon_utils.bitmap_m"])

        // BlurModel & BlurController must resolve dynamically and ignore inner/decoy classes & decoy setters
        assertEquals("m4.BlurModelObf", symbolMap["blur_model.cls"])
        assertEquals("getPsObf", symbolMap["blur_model.get_ps"])
        assertEquals("psField", symbolMap["blur_model.ps_field"])
        assertEquals("setPsObf", symbolMap["blur_model.set_ps"])
        assertEquals("m4.BlurCtrlObf", symbolMap["blur_ctrl.cls"])
    }

    private open class BaseCellSpanStub {
        @JvmField var a: Int = 0
        @JvmField var b: Int = 0
        @JvmField var c: Int = 2
        @JvmField var d: Int = 1
    }

    private class DerivedCellSpanStub : BaseCellSpanStub()

    @Test
    fun getFieldOrNullWalksSuperclassHierarchy() {
        val xField = LauncherSymbolResolver.getFieldOrNull(DerivedCellSpanStub::class.java, "c")
        val yField = LauncherSymbolResolver.getFieldOrNull(DerivedCellSpanStub::class.java, "d")
        assertNotNull(xField)
        assertNotNull(yField)
        val instance = DerivedCellSpanStub()
        assertEquals(2, xField!!.getInt(instance))
        assertEquals(1, yField!!.getInt(instance))
    }

    @Test
    fun scansJumboStringAndHandlesInvalidDexGracefully() {
        val dex = buildSyntheticObfuscatedLauncherDex(useJumboConstString = true)
        val result = DexBytecodeScanner.scanDexBytes(
            dexFiles = listOf(byteArrayOf(0x00, 0x01, 0x02), dex),
            query = DexScanQuery(
                anchorStrings = setOf("SvgThemeIconManager_aar", "getIconBackColor"),
                fieldTraceRules = listOf(
                    FieldTraceRule("scale_rule", ", pagedViewToPreviewScale: ")
                )
            )
        )

        val tfMatch = result.methodHits.firstOrNull {
            it.matchedAnchors.contains("SvgThemeIconManager_aar") &&
                it.matchedAnchors.contains("getIconBackColor")
        }
        assertNotNull(tfMatch)
        assertEquals("z1.ThemeObf", tfMatch!!.className)
        assertEquals("colorsObf", tfMatch.methodName)

        val trace = result.fieldTraces["scale_rule"]
        assertNotNull(trace)
        assertTrue(trace!!.any { !it.isWrite && it.fieldName == "scaleField" && it.fieldTypeDescriptor == "F" })
    }

    private fun buildSyntheticObfuscatedLauncherDex(useJumboConstString: Boolean = false): ByteArray {
        val builder = MiniDexBuilder()

        val tVoid = builder.internType("V")
        val tBool = builder.internType("Z")
        val tInt = builder.internType("I")
        val tFloat = builder.internType("F")
        val tIntArray = builder.internType("[I")
        val tString = builder.internType("Ljava/lang/String;")
        val tObj = builder.internType("Ljava/lang/Object;")
        val tView = builder.internType("Landroid/view/View;")
        val tBitmap = builder.internType("Landroid/graphics/Bitmap;")
        val tIrm = builder.internType("Lcom/example/iconredrawmanager/IconRedrawManager;")

        val tIconCache = builder.internType("Lx9/IconCacheObf;")
        val tTheme = builder.internType("Lz1/ThemeObf;")
        val tHolder = builder.internType("Lh4/HolderObf;")
        val tD0 = builder.internType("Lp2/FolderMetricsObf;")
        val tCellSpan = builder.internType("Lcom/bbk/launcher2/launcherCommon/util/q;")
        val tTransApi = builder.internType("Lt0/TransApiObf;")
        val tWrongUtils = builder.internType("Lcom/bbk/launcher2/util/z;")
        val tIconUtils = builder.internType("Lf4/IconUtilsObf;")
        val tDecoyPs = builder.internType("Lb5/DecoyPowerSaveObf;")
        val tBlurModel = builder.internType("Lm4/BlurModelObf;")
        val tBlurCtrlInner = builder.internType("Lm4/BlurCtrlObf\$Inner;")
        val tBlurCtrl = builder.internType("Lm4/BlurCtrlObf;")

        val sLogIconCache = builder.internString("Launcher.IconCache")
        val sClearMem = builder.internString("clearIconCacheBitmap")
        val sSqlWhere = builder.internString(" = NULL WHERE ")
        val sSqlDone = builder.internString("clearAllDbIcons done, total=")
        val sTfAar = builder.internString("SvgThemeIconManager_aar")
        val sTfBack = builder.internString("getIconBackColor")
        val sD0Anchor = builder.internString("{folderCellCountX: ")
        val sD0ScaleAnchor = builder.internString(", pagedViewToPreviewScale: ")
        val sCellColon = builder.internString(" : ")
        val sLogUtils = builder.internString("Launcher.Utilities")
        val sLogIconUtils = builder.internString("Launcher.IconUtilities")
        val sGetViewBmp = builder.internString("getViewBitmap width ")
        val sBlurModel = builder.internString("BlurModel")
        val sPowerSaveType = builder.internString("power_save_type")
        val sBlurCtrl = builder.internString("Launcher.BlurController")

        val fHolderMgr = builder.internField(tHolder, "mgrField", tIrm)
        val fD0Scale = builder.internField(tD0, "scaleField", tFloat)
        val fSpanX = builder.internField(tCellSpan, "sx", tInt)
        val fSpanY = builder.internField(tCellSpan, "sy", tInt)
        val fBlurOther = builder.internField(tBlurModel, "otherField", tInt)
        val fBlurPs = builder.internField(tBlurModel, "psField", tInt)

        val pVoidV = builder.internProto("V", emptyList())
        val pBoolV = builder.internProto("V", listOf(tBool))
        val pIntV = builder.internProto("V", listOf(tInt))
        val pVoidInt = builder.internProto("I", emptyList())
        val pVoidIntArr = builder.internProto("[I", emptyList())
        val pVoidString = builder.internProto("Ljava/lang/String;", emptyList())
        val pVoidBool = builder.internProto("Z", emptyList())
        val pVoidTrans = builder.internProto("Lt0/TransApiObf;", emptyList())
        val pViewIntIntBmp = builder.internProto("Landroid/graphics/Bitmap;", listOf(tView, tInt, tInt))

        val mIconCacheClearMem = builder.internMethod(tIconCache, "clearMemObf", pBoolV)
        val mIconCacheClearDb = builder.internMethod(tIconCache, "clearDbObf", pVoidV)
        val mThemeColors = builder.internMethod(tTheme, "colorsObf", pVoidIntArr)
        val mHolderGetTrans = builder.internMethod(tHolder, "getTransApiObf", pVoidTrans)
        val mD0ToString = builder.internMethod(tD0, "toString", pVoidString)
        val mCellSpanToString = builder.internMethod(tCellSpan, "toString", pVoidString)
        val mTransIsRunning = builder.internMethod(tTransApi, "isAppOpenOrCloseAnimationRunning", pVoidBool)
        val mWrongGetBmp = builder.internMethod(tWrongUtils, "a2", pViewIntIntBmp)
        val mIconGetBmp = builder.internMethod(tIconUtils, "getBmpObf", pViewIntIntBmp)
        val mDecoyGetPs = builder.internMethod(tDecoyPs, "readPsDecoy", pVoidInt)
        val mBlurModelLog = builder.internMethod(tBlurModel, "logTagObf", pVoidV)
        val mBlurModelGetPs = builder.internMethod(tBlurModel, "getPsObf", pVoidInt)
        val mBlurModelSetOther = builder.internMethod(tBlurModel, "setOtherObf", pIntV)
        val mBlurModelSetPs = builder.internMethod(tBlurModel, "setPsObf", pIntV)
        val mBlurCtrlInnerLog = builder.internMethod(tBlurCtrlInner, "run", pVoidV)
        val mBlurCtrlLog = builder.internMethod(tBlurCtrl, "initObf", pVoidV)

        fun constStringInsn(strKey: String, strIdOf: (String) -> Int): ShortArray {
            val strIdx = strIdOf(strKey)
            return if (useJumboConstString) {
                shortArrayOf(0x001b.toShort(), (strIdx and 0xFFFF).toShort(), ((strIdx ushr 16) and 0xFFFF).toShort())
            } else {
                shortArrayOf(0x001a.toShort(), (strIdx and 0xFFFF).toShort())
            }
        }

        val cClearMem: (StringIdLookup) -> ByteArray = { s ->
            buildCodeItem(
                *constStringInsn(sLogIconCache, s),
                *constStringInsn(sClearMem, s),
                0x000e.toShort()
            )
        }
        val cClearDb: (StringIdLookup) -> ByteArray = { s ->
            buildCodeItem(
                *constStringInsn(sSqlWhere, s),
                *constStringInsn(sSqlDone, s),
                0x000e.toShort()
            )
        }
        val cThemeColors: (StringIdLookup) -> ByteArray = { s ->
            buildCodeItem(
                *constStringInsn(sTfAar, s),
                *constStringInsn(sTfBack, s),
                0x000e.toShort()
            )
        }
        val cHolderGetTrans: (StringIdLookup) -> ByteArray = { _ -> buildCodeItem(0x000e.toShort()) }
        val cD0ToString: (StringIdLookup) -> ByteArray = { s ->
            buildCodeItem(
                *constStringInsn(sD0Anchor, s),
                *constStringInsn(sD0ScaleAnchor, s),
                0x0053.toShort(),
                fD0Scale.toShort(),
                0x000e.toShort()
            )
        }
        val cCellSpanToString: (StringIdLookup) -> ByteArray = { s ->
            buildCodeItem(
                *constStringInsn(sCellColon, s),
                0x0052.toShort(),
                fSpanX.toShort(),
                0x0052.toShort(),
                fSpanY.toShort(),
                0x000e.toShort()
            )
        }
        val cWrongGetBmp: (StringIdLookup) -> ByteArray = { s ->
            buildCodeItem(
                *constStringInsn(sLogUtils, s),
                *constStringInsn(sGetViewBmp, s),
                0x000e.toShort()
            )
        }
        val cIconGetBmp: (StringIdLookup) -> ByteArray = { s ->
            buildCodeItem(
                *constStringInsn(sLogIconUtils, s),
                *constStringInsn(sGetViewBmp, s),
                0x000e.toShort()
            )
        }
        val cDecoyGetPs: (StringIdLookup) -> ByteArray = { s ->
            buildCodeItem(
                *constStringInsn(sPowerSaveType, s),
                0x000e.toShort()
            )
        }
        val cBlurModelLog: (StringIdLookup) -> ByteArray = { s ->
            buildCodeItem(
                *constStringInsn(sBlurModel, s),
                0x000e.toShort()
            )
        }
        val cBlurModelGetPs: (StringIdLookup) -> ByteArray = { s ->
            buildCodeItem(
                *constStringInsn(sPowerSaveType, s),
                0x0059.toShort(), // iput -> psField
                fBlurPs.toShort(),
                0x000e.toShort()
            )
        }
        val cBlurModelSetOther: (StringIdLookup) -> ByteArray = { _ ->
            buildCodeItem(
                0x0059.toShort(), // iput -> otherField
                fBlurOther.toShort(),
                0x000e.toShort()
            )
        }
        val cBlurModelSetPs: (StringIdLookup) -> ByteArray = { _ ->
            buildCodeItem(
                0x0059.toShort(), // iput -> psField
                fBlurPs.toShort(),
                0x000e.toShort()
            )
        }
        val cBlurCtrlLog: (StringIdLookup) -> ByteArray = { s ->
            buildCodeItem(
                *constStringInsn(sBlurCtrl, s),
                0x000e.toShort()
            )
        }

        builder.addClass(
            classTypeIdx = tIconCache,
            superTypeIdx = tObj,
            virtualMethods = listOf(
                MiniMethodDef(mIconCacheClearMem, 0x0001, cClearMem),
                MiniMethodDef(mIconCacheClearDb, 0x0001, cClearDb)
            )
        )
        builder.addClass(
            classTypeIdx = tTheme,
            superTypeIdx = tObj,
            directMethods = listOf(
                MiniMethodDef(mThemeColors, 0x0009, cThemeColors)
            )
        )
        builder.addClass(
            classTypeIdx = tHolder,
            superTypeIdx = tObj,
            staticFields = listOf(MiniFieldDef(fHolderMgr, 0x0009)),
            directMethods = listOf(
                MiniMethodDef(mHolderGetTrans, 0x0009, cHolderGetTrans)
            )
        )
        builder.addClass(
            classTypeIdx = tD0,
            superTypeIdx = tObj,
            instanceFields = listOf(MiniFieldDef(fD0Scale, 0x0001)),
            virtualMethods = listOf(
                MiniMethodDef(mD0ToString, 0x0001, cD0ToString)
            )
        )
        builder.addClass(
            classTypeIdx = tCellSpan,
            superTypeIdx = tObj,
            instanceFields = listOf(
                MiniFieldDef(fSpanX, 0x0001),
                MiniFieldDef(fSpanY, 0x0001)
            ),
            virtualMethods = listOf(
                MiniMethodDef(mCellSpanToString, 0x0001, cCellSpanToString)
            )
        )
        builder.addClass(
            classTypeIdx = tTransApi,
            superTypeIdx = tObj,
            accessFlags = 0x0201,
            virtualMethods = listOf(
                MiniMethodDef(mTransIsRunning, 0x0401, null)
            )
        )
        // Intentionally add Launcher.Utilities BEFORE Launcher.IconUtilities to match real DEX order
        builder.addClass(
            classTypeIdx = tWrongUtils,
            superTypeIdx = tObj,
            directMethods = listOf(
                MiniMethodDef(mWrongGetBmp, 0x0009, cWrongGetBmp)
            )
        )
        builder.addClass(
            classTypeIdx = tIconUtils,
            superTypeIdx = tObj,
            directMethods = listOf(
                MiniMethodDef(mIconGetBmp, 0x0009, cIconGetBmp)
            )
        )
        // Decoy power_save_type caller & inner BlurController placed BEFORE real classes
        builder.addClass(
            classTypeIdx = tDecoyPs,
            superTypeIdx = tObj,
            virtualMethods = listOf(
                MiniMethodDef(mDecoyGetPs, 0x0001, cDecoyGetPs)
            )
        )
        builder.addClass(
            classTypeIdx = tBlurModel,
            superTypeIdx = tObj,
            instanceFields = listOf(
                MiniFieldDef(fBlurOther, 0x0001),
                MiniFieldDef(fBlurPs, 0x0001)
            ),
            virtualMethods = listOf(
                MiniMethodDef(mBlurModelLog, 0x0001, cBlurModelLog),
                MiniMethodDef(mBlurModelGetPs, 0x0001, cBlurModelGetPs),
                MiniMethodDef(mBlurModelSetOther, 0x0001, cBlurModelSetOther),
                MiniMethodDef(mBlurModelSetPs, 0x0001, cBlurModelSetPs)
            )
        )
        builder.addClass(
            classTypeIdx = tBlurCtrlInner,
            superTypeIdx = tObj,
            virtualMethods = listOf(
                MiniMethodDef(mBlurCtrlInnerLog, 0x0001, cBlurCtrlLog)
            )
        )
        builder.addClass(
            classTypeIdx = tBlurCtrl,
            superTypeIdx = tObj,
            virtualMethods = listOf(
                MiniMethodDef(mBlurCtrlLog, 0x0001, cBlurCtrlLog)
            )
        )

        // Prevent unused warning on tVoid / tInt / tString / tBitmap IDs
        check(tVoid >= 0 && tInt >= 0 && tString >= 0 && tBitmap >= 0)
        return builder.build()
    }

    private fun buildCodeItem(vararg insns: Short): ByteArray {
        val out = ByteBuffer.allocate(16 + insns.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        out.putShort(4) // registers_size
        out.putShort(1) // ins_size
        out.putShort(0) // outs_size
        out.putShort(0) // tries_size
        out.putInt(0)   // debug_info_off
        out.putInt(insns.size) // insns_size
        for (unit in insns) {
            out.putShort(unit)
        }
        return out.array()
    }

    private data class MiniFieldDef(val fieldId: Int, val accessFlags: Int)
    private class StringIdLookup(private val map: Map<String, Int>) : (String) -> Int {
        override fun invoke(key: String): Int = map.getValue(key)
    }
    private data class MiniMethodDef(
        val methodId: Int,
        val accessFlags: Int,
        val codeBuilder: ((StringIdLookup) -> ByteArray)?
    )

    private class MiniDexBuilder {
        private val strings = linkedSetOf<String>()
        private val types = linkedSetOf<String>()
        private val protos = ArrayList<Triple<String, String, List<String>>>()
        private val fields = ArrayList<Triple<String, String, String>>()
        private val methods = ArrayList<Triple<String, String, Int>>()
        private val classes = ArrayList<ClassSpec>()

        private data class ClassSpec(
            val classDesc: String,
            val superDesc: String,
            val accessFlags: Int,
            val staticFields: List<MiniFieldDef>,
            val instanceFields: List<MiniFieldDef>,
            val directMethods: List<MiniMethodDef>,
            val virtualMethods: List<MiniMethodDef>
        )

        fun internString(s: String): String {
            strings.add(s)
            return s
        }

        fun internType(desc: String): Int {
            strings.add(desc)
            types.add(desc)
            return types.indexOf(desc)
        }

        fun internProto(retDesc: String, params: List<Int>): Int {
            val typeList = types.toList()
            val paramDescs = params.map { typeList[it] }
            strings.add(retDesc)
            strings.add(retDesc.take(1))
            val spec = Triple(retDesc.take(1), retDesc, paramDescs)
            val idx = protos.indexOf(spec)
            return if (idx >= 0) idx else {
                protos.add(spec)
                protos.size - 1
            }
        }

        fun internField(ownerTypeIdx: Int, name: String, fieldTypeIdx: Int): Int {
            val typeList = types.toList()
            strings.add(name)
            val spec = Triple(typeList[ownerTypeIdx], name, typeList[fieldTypeIdx])
            val idx = fields.indexOf(spec)
            return if (idx >= 0) idx else {
                fields.add(spec)
                fields.size - 1
            }
        }

        fun internMethod(ownerTypeIdx: Int, name: String, protoIdx: Int): Int {
            val typeList = types.toList()
            strings.add(name)
            val spec = Triple(typeList[ownerTypeIdx], name, protoIdx)
            val idx = methods.indexOf(spec)
            return if (idx >= 0) idx else {
                methods.add(spec)
                methods.size - 1
            }
        }

        fun addClass(
            classTypeIdx: Int,
            superTypeIdx: Int,
            accessFlags: Int = 0x0001,
            staticFields: List<MiniFieldDef> = emptyList(),
            instanceFields: List<MiniFieldDef> = emptyList(),
            directMethods: List<MiniMethodDef> = emptyList(),
            virtualMethods: List<MiniMethodDef> = emptyList()
        ) {
            val typeList = types.toList()
            classes.add(
                ClassSpec(
                    classDesc = typeList[classTypeIdx],
                    superDesc = typeList[superTypeIdx],
                    accessFlags = accessFlags,
                    staticFields = staticFields,
                    instanceFields = instanceFields,
                    directMethods = directMethods,
                    virtualMethods = virtualMethods
                )
            )
        }

        fun build(): ByteArray {
            val sortedStrings = strings.sorted()
            val strMap = sortedStrings.withIndex().associate { it.value to it.index }
            val lookup = StringIdLookup(strMap)

            val typeList = types.toList().sortedBy { strMap.getValue(it) }
            val typeMap = typeList.withIndex().associate { it.value to it.index }

            val origTypes = types.toList()

            val headerSize = 0x70
            val stringIdsOff = headerSize
            val typeIdsOff = stringIdsOff + sortedStrings.size * 4
            val protoIdsOff = typeIdsOff + typeList.size * 4
            val fieldIdsOff = protoIdsOff + protos.size * 12
            val methodIdsOff = fieldIdsOff + fields.size * 8
            val classDefsOff = methodIdsOff + methods.size * 8
            val dataStart = classDefsOff + classes.size * 32

            val dataOut = ByteArrayOutputStream()
            fun writeAligned4() {
                while ((dataStart + dataOut.size()) % 4 != 0) dataOut.write(0)
            }
            fun currentDataOff(): Int = dataStart + dataOut.size()
            fun writeU16(v: Int) {
                dataOut.write(v and 0xFF)
                dataOut.write((v ushr 8) and 0xFF)
            }
            fun writeU32(v: Int) {
                dataOut.write(v and 0xFF)
                dataOut.write((v ushr 8) and 0xFF)
                dataOut.write((v ushr 16) and 0xFF)
                dataOut.write((v ushr 24) and 0xFF)
            }
            fun writeUleb(value: Int) {
                var v = value
                do {
                    var b = v and 0x7F
                    v = v ushr 7
                    if (v != 0) b = b or 0x80
                    dataOut.write(b)
                } while (v != 0)
            }

            // 1. Write string_data entries
            val stringDataOffs = IntArray(sortedStrings.size)
            for ((i, s) in sortedStrings.withIndex()) {
                stringDataOffs[i] = currentDataOff()
                writeUleb(s.length)
                dataOut.write(s.toByteArray(Charsets.UTF_8))
                dataOut.write(0)
            }

            // 2. Write proto parameter type_lists
            val protoParamOffs = IntArray(protos.size)
            for ((i, proto) in protos.withIndex()) {
                if (proto.third.isNotEmpty()) {
                    writeAligned4()
                    protoParamOffs[i] = currentDataOff()
                    writeU32(proto.third.size)
                    for (pDesc in proto.third) {
                        writeU16(typeMap.getValue(pDesc))
                    }
                }
            }

            val classDataOffs = IntArray(classes.size)
            for ((ci, cls) in classes.withIndex()) {
                fun writeMethodsWithCode(list: List<MiniMethodDef>): List<Pair<MiniMethodDef, Int>> {
                    return list.map { m ->
                        val off = if (m.codeBuilder != null) {
                            writeAligned4()
                            val start = currentDataOff()
                            dataOut.write(m.codeBuilder.invoke(lookup))
                            start
                        } else {
                            0
                        }
                        m to off
                    }
                }
                val dmCodes = writeMethodsWithCode(cls.directMethods)
                val vmCodes = writeMethodsWithCode(cls.virtualMethods)

                classDataOffs[ci] = currentDataOff()
                writeUleb(cls.staticFields.size)
                writeUleb(cls.instanceFields.size)
                writeUleb(cls.directMethods.size)
                writeUleb(cls.virtualMethods.size)

                var prev = 0
                for (f in cls.staticFields.sortedBy { it.fieldId }) {
                    writeUleb(f.fieldId - prev); writeUleb(f.accessFlags); prev = f.fieldId
                }
                prev = 0
                for (f in cls.instanceFields.sortedBy { it.fieldId }) {
                    writeUleb(f.fieldId - prev); writeUleb(f.accessFlags); prev = f.fieldId
                }
                prev = 0
                for ((m, cOff) in dmCodes.sortedBy { it.first.methodId }) {
                    writeUleb(m.methodId - prev); writeUleb(m.accessFlags); writeUleb(cOff); prev = m.methodId
                }
                prev = 0
                for ((m, cOff) in vmCodes.sortedBy { it.first.methodId }) {
                    writeUleb(m.methodId - prev); writeUleb(m.accessFlags); writeUleb(cOff); prev = m.methodId
                }
            }

            val totalSize = dataStart + dataOut.size()
            val dex = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)

            // Header
            dex.put(byteArrayOf(0x64, 0x65, 0x78, 0x0A, 0x30, 0x33, 0x35, 0x00))
            dex.putInt(0) // checksum
            dex.put(ByteArray(20)) // signature
            dex.putInt(totalSize)
            dex.putInt(headerSize)
            dex.putInt(0x12345678) // ENDIAN_CONSTANT
            dex.putInt(0); dex.putInt(0) // link
            dex.putInt(0) // map_off
            dex.putInt(sortedStrings.size); dex.putInt(stringIdsOff)
            dex.putInt(typeList.size); dex.putInt(typeIdsOff)
            dex.putInt(protos.size); dex.putInt(protoIdsOff)
            dex.putInt(fields.size); dex.putInt(fieldIdsOff)
            dex.putInt(methods.size); dex.putInt(methodIdsOff)
            dex.putInt(classes.size); dex.putInt(classDefsOff)
            dex.putInt(dataOut.size()); dex.putInt(dataStart)

            // Wait: patch stringIds inside codeItems? No! Since sId values were passed as -1 before sorting,
            // build() resolves exact sorted string indices AFTER populating tables!
            // Actually patch the insns right below by reconstructing or passing sorted IDs cleanly!
            check(origTypes.isNotEmpty())

            // Re-emit sections deterministically: string_ids
            dex.position(stringIdsOff)
            for (off in stringDataOffs) dex.putInt(off)

            // type_ids
            dex.position(typeIdsOff)
            for (desc in typeList) dex.putInt(strMap.getValue(desc))

            // proto_ids
            dex.position(protoIdsOff)
            for ((i, p) in protos.withIndex()) {
                dex.putInt(strMap.getValue(p.first))
                dex.putInt(typeMap.getValue(p.second))
                dex.putInt(protoParamOffs[i])
            }

            // field_ids
            dex.position(fieldIdsOff)
            for ((ownerDesc, fName, fTypeDesc) in fields) {
                dex.putShort(typeMap.getValue(ownerDesc).toShort())
                dex.putShort(typeMap.getValue(fTypeDesc).toShort())
                dex.putInt(strMap.getValue(fName))
            }

            // method_ids
            dex.position(methodIdsOff)
            for ((ownerDesc, mName, pIdx) in methods) {
                dex.putShort(typeMap.getValue(ownerDesc).toShort())
                dex.putShort(pIdx.toShort())
                dex.putInt(strMap.getValue(mName))
            }

            // class_defs
            dex.position(classDefsOff)
            for ((ci, cls) in classes.withIndex()) {
                dex.putInt(typeMap.getValue(cls.classDesc))
                dex.putInt(cls.accessFlags)
                dex.putInt(typeMap.getValue(cls.superDesc))
                dex.putInt(0) // interfaces_off
                dex.putInt(-1) // source_file_idx
                dex.putInt(0) // annotations_off
                dex.putInt(classDataOffs[ci])
                dex.putInt(0) // static_values_off
            }

            dex.position(dataStart)
            dex.put(dataOut.toByteArray())
            return dex.array()
        }
    }
}
