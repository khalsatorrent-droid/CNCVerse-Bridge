package com.cncverse.stremiobridge.plugin

import com.cncverse.stremiobridge.state.ServerState
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Rewrites dex2jar output so plugins run safely on the desktop JVM:
 *
 *  1. Android UI calls (widgets, views, dialogs, androidx) are passed through
 *     WHEN the host provides a matching recording stub member — this is what
 *     makes full plugin settings UIs render through ShadowUi. Calls with no
 *     stub are replaced with stack-neutral no-ops returning default values,
 *     so unknown APIs degrade that one feature instead of crashing.
 *  2. System.exit / Runtime.exit / Runtime.exec are redirected to guards so a
 *     plugin can't kill or fork from the bridge process.
 *  3. dex2jar renames inline-class methods ("box-impl" → "box_impl"); the
 *     names are restored so Kotlin linkage works.
 *
 * Android classes with FUNCTIONAL stubs (util, text, net, os, content) are not
 * touched at all — they always ran for real.
 */
object PluginBytecodeTransformer {

    /** Cache/transformer version — bump when passthrough behavior changes. */
    const val VERSION = 6

    /** Entry of a converted jar: Android interfaces the extension implements that this app does not have (see the loader's stubs). */
    const val INTERFACES_ENTRY = "META-INF/cnc-interfaces.txt"

    /** (owner, name, desc) → member exists on the host stubs? */
    private val methodCache = ConcurrentHashMap<String, Boolean>()
    private val fieldCache = ConcurrentHashMap<String, Boolean>()

    private val hostClassLoader: ClassLoader get() = PluginBytecodeTransformer::class.java.classLoader

    private fun loadHostClass(internalName: String): Class<*>? =
        try {
            hostClassLoader.loadClass(internalName.replace('/', '.'))
        } catch (_: Throwable) {
            null
        }

    private fun loadDescriptorType(descriptor: String): Class<*>? = try {
        when (descriptor) {
            "V" -> java.lang.Void.TYPE
            "Z" -> java.lang.Boolean.TYPE
            "B" -> java.lang.Byte.TYPE
            "C" -> java.lang.Character.TYPE
            "S" -> java.lang.Short.TYPE
            "I" -> java.lang.Integer.TYPE
            "J" -> java.lang.Long.TYPE
            "F" -> java.lang.Float.TYPE
            "D" -> java.lang.Double.TYPE
            else -> when {
                descriptor.startsWith("L") -> loadHostClass(descriptor.substring(1, descriptor.length - 1).replace('/', '.'))
                descriptor.startsWith("[") -> {
                    // Arrays: normalize to dotted name with []
                    val element = descriptor.removePrefix("[" )
                    val cls = when {
                        element.startsWith("L") -> loadHostClass(element.substring(1, element.length - 1).replace('/', '.'))
                        else -> loadDescriptorType(element)
                    }
                    cls?.let { c -> java.lang.reflect.Array.newInstance(c, 0).javaClass }
                }
                else -> null
            }
        }
    } catch (_: Throwable) {
        null
    }

    /**
     * True when the host stub (or any supertype) declares this exact member —
     * meaning the call can safely execute against the recording stub.
     */
    private fun memberResolves(owner: String, name: String, desc: String, wantMethod: Boolean): Boolean {
        val cacheKey = "$owner|$name|$desc|$wantMethod"
        val cached = (if (wantMethod) methodCache else fieldCache)[cacheKey]
        if (cached != null) return cached

        val result = try {
            val cls = loadHostClass(owner) ?: return false.also { store(cacheKey, false, wantMethod) }
            if (wantMethod) {
                val argTypes = Type.getArgumentTypes(desc).mapNotNull { loadDescriptorType(it.descriptor) }
                if (argTypes.size != Type.getArgumentTypes(desc).size) {
                    // A parameter type doesn't exist on the host — cannot resolve
                    return false.also { store(cacheKey, false, wantMethod) }
                }
                var c: Class<*>? = cls
                while (c != null) {
                    try {
                        val m = c.getDeclaredMethod(name, *argTypes.toTypedArray())
                        if (java.lang.reflect.Modifier.isPublic(m.modifiers)) {
                            return true.also { store(cacheKey, true, wantMethod) }
                        }
                    } catch (_: NoSuchMethodException) {
                    }
                    c = c.superclass
                }
                // interface default methods (including inherited ones)
                fun walkInterface(iface: Class<*>): Boolean {
                    try {
                        val m = iface.getMethod(name, *argTypes.toTypedArray())
                        if (java.lang.reflect.Modifier.isPublic(m.modifiers)) return true
                    } catch (_: NoSuchMethodException) {
                    }
                    return iface.interfaces.any { walkInterface(it) }
                }
                cls.interfaces.any { walkInterface(it) }
            } else {
                var c: Class<*>? = cls
                while (c != null) {
                    try {
                        val f = c.getDeclaredField(name)
                        if (java.lang.reflect.Modifier.isPublic(f.modifiers)) {
                            return true.also { store(cacheKey, true, wantMethod) }
                        }
                    } catch (_: NoSuchFieldException) {
                    }
                    c = c.superclass
                }
                false
            }
        } catch (_: Throwable) {
            false
        }
        store(cacheKey, result, wantMethod)
        return result
    }

    private fun store(key: String, value: Boolean, wantMethod: Boolean) {
        if (wantMethod) methodCache[key] = value else fieldCache[key] = value
    }

    /** A class of the extension itself: what it extends and implements, and the methods and fields it declares. */
    private class Own(val superName: String?, val interfaces: List<String>, val isInterface: Boolean, val members: Set<String>)

    private fun readOwn(bytes: ByteArray): Pair<String, Own> {
        val r = ClassReader(bytes)
        val members = HashSet<String>()
        r.accept(object : ClassVisitor(Opcodes.ASM9) {
            override fun visitMethod(access: Int, name: String, descriptor: String, signature: String?, exceptions: Array<out String>?): MethodVisitor? {
                members += name + descriptor
                return null
            }
            override fun visitField(access: Int, name: String, descriptor: String, signature: String?, value: Any?): org.objectweb.asm.FieldVisitor? {
                members += name + descriptor
                return null
            }
        }, ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
        return r.className to Own(r.superName, r.interfaces.toList(), r.access and Opcodes.ACC_INTERFACE != 0, members)
    }

    private fun isAndroid(owner: String): Boolean =
        owner.startsWith("android/") || owner.startsWith("androidx/") || owner.startsWith("com/google/android/material/")

    /**
     * A member asked of a class of the extension that it inherits from an Android class ("AnnouncerCard.setClipToOutline"): false
     * when neither the extension's own classes nor the stand-in for the Android class have it.
     */
    private fun inheritedResolves(own: Map<String, Own>, owner: String, name: String, desc: String, wantMethod: Boolean): Boolean {
        var c: String? = owner
        var guard = 0
        while (c != null && guard++ < 50) {
            val o = own[c] ?: return !isAndroid(c) || memberResolves(c, name, desc, wantMethod)
            if ((name + desc) in o.members) return true
            if (o.interfaces.any { it in own || !isAndroid(it) }) return true // may come from there
            c = o.superName
        }
        return true
    }

    private val MANGLED = Regex("^(.+)_(impl\\d*|[A-Za-z0-9]{7})$")

    /**
     * dex2jar writes "_" for the "-" in the names Kotlin gives functions with value classes (`delay-VtjQ1oo` for a Duration,
     * `trySend-JP2dKIU`...). Called on a class of this app they have to be written as they are, or the call fails
     * (every one of phisher98's extensions calls the first one).
     */
    private fun hostName(owner: String, name: String, desc: String): String {
        val m = MANGLED.matchEntire(name) ?: return name
        if (memberResolves(owner, name, desc, wantMethod = true)) return name
        val real = m.groupValues[1] + "-" + m.groupValues[2]
        return if (memberResolves(owner, real, desc, wantMethod = true)) real else name
    }

    /** Things only class files of Java 8 (52) and newer may contain. */
    private fun needsJava8(bytes: ByteArray): Boolean {
        var needs = false
        val r = ClassReader(bytes)
        val isInterface = r.access and Opcodes.ACC_INTERFACE != 0
        r.accept(object : ClassVisitor(Opcodes.ASM9) {
            override fun visitMethod(access: Int, name: String, descriptor: String, signature: String?, exceptions: Array<out String>?): MethodVisitor {
                if (isInterface && access and Opcodes.ACC_ABSTRACT == 0 && name != "<clinit>") needs = true
                return object : MethodVisitor(Opcodes.ASM9) {
                    override fun visitInvokeDynamicInsn(name: String, descriptor: String, handle: org.objectweb.asm.Handle, vararg args: Any?) { needs = true }
                    override fun visitMethodInsn(opcode: Int, owner: String, name: String, descriptor: String, itf: Boolean) {
                        if (itf && opcode != Opcodes.INVOKEINTERFACE) needs = true
                    }
                }
            }
        }, ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
        return needs
    }

    fun transform(jarFile: File) {
        val tempFile = File(jarFile.absolutePath + ".tmp")
        val entries = ArrayList<Pair<String, ByteArray>>()
        ZipInputStream(FileInputStream(jarFile)).use { zis ->
            while (true) { val e = zis.nextEntry ?: break; if (!e.isDirectory) entries += e.name to zis.readBytes() }
        }
        val own = HashMap<String, Own>()
        for ((n, b) in entries) if (n.endsWith(".class")) readOwn(b).let { own[it.first] = it.second }

        fun supersOf(name: String): List<String> {
            val out = ArrayList<String>()
            var c: String? = name
            while (c != null && out.size < 60) {
                out += c
                val o = own[c]
                c = if (o != null) o.superName else {
                    var k: Class<*>? = loadHostClass(c)?.superclass
                    while (k != null) { out += k.name.replace('.', '/'); k = k.superclass }
                    null
                }
            }
            return out
        }

        ZipOutputStream(FileOutputStream(tempFile)).use { zos ->
            val missing = own.values.flatMap { o -> o.interfaces }.toSet().filter { it !in own && isAndroid(it) && loadHostClass(it) == null }
            if (missing.isNotEmpty()) {
                zos.putNextEntry(ZipEntry(INTERFACES_ENTRY)); zos.write(missing.joinToString("\n") { it.replace('/', '.') }.toByteArray()); zos.closeEntry()
            }
                for ((entryName, bytes) in entries) {
                    if (entryName == INTERFACES_ENTRY) continue
                    zos.putNextEntry(ZipEntry(entryName))
                    if (entryName.endsWith(".class")) {
                        // An extension built for a newer Android (dex version 038) comes out as Java 8 classes without the frames
                        // Java wants in those ("Expecting a stackmap frame"): not one of them loaded. As Java 5 classes they need
                        // none; the few that use something newer get theirs computed.
                        val newer = ClassReader(bytes).readUnsignedShort(6) > Opcodes.V1_6
                        val frames = newer && needsJava8(bytes)
                        // (the stack size it notes for them is too small as well, so that is counted again)
                        val writer = if (!frames) ClassWriter(ClassWriter.COMPUTE_MAXS) else object : ClassWriter(COMPUTE_FRAMES) {
                            override fun getCommonSuperClass(type1: String, type2: String): String {
                                if (type1 == type2) return type1
                                val a = supersOf(type1)
                                return supersOf(type2).firstOrNull { it in a } ?: "java/lang/Object"
                            }
                        }
                        val visitor = object : ClassVisitor(Opcodes.ASM9, writer) {
                            override fun visit(version: Int, access: Int, name: String, signature: String?, superName: String?, interfaces: Array<out String>?) =
                                super.visit(if (newer && !frames) Opcodes.V1_5 else version, access, name, signature, superName, interfaces)

                            override fun visitMethod(
                                access: Int,
                                name: String,
                                descriptor: String?,
                                signature: String?,
                                exceptions: Array<out String>?,
                            ): MethodVisitor {
                                val mv = super.visitMethod(access, fixMethodName(name), descriptor, signature, exceptions)
                                return object : MethodVisitor(Opcodes.ASM9, mv) {

                                    private fun isUIClass(owner: String): Boolean {
                                        // NOTE: android.view.{View,ViewGroup,LayoutInflater} stay
                                        // FUNCTIONAL (needed for inflate + findViewById during
                                        // settings discovery); widgets/dialogs/androidx/material
                                        // calls resolve against the recording stubs.
                                        if (owner == "android/webkit/CookieManager") return false
                                        return owner.startsWith("android/widget/") ||
                                            owner.startsWith("android/app/") ||
                                            owner.startsWith("androidx/") ||
                                            owner.startsWith("com/google/android/material/") ||
                                            owner.startsWith("android/graphics/drawable/") ||
                                            owner.startsWith("android/webkit/")
                                    }

                                    private fun pushDefault(type: Type) {
                                        when (type.sort) {
                                            Type.VOID -> {}
                                            Type.BOOLEAN, Type.CHAR, Type.BYTE, Type.SHORT, Type.INT -> super.visitInsn(Opcodes.ICONST_0)
                                            Type.FLOAT -> super.visitInsn(Opcodes.FCONST_0)
                                            Type.LONG -> super.visitInsn(Opcodes.LCONST_0)
                                            Type.DOUBLE -> super.visitInsn(Opcodes.DCONST_0)
                                            Type.ARRAY, Type.OBJECT -> super.visitInsn(Opcodes.ACONST_NULL)
                                        }
                                    }

                                    private fun popType(type: Type) {
                                        if (type.size == 2) {
                                            super.visitInsn(Opcodes.POP2)
                                        } else {
                                            super.visitInsn(Opcodes.POP)
                                        }
                                    }

                                    override fun visitMethodInsn(
                                        opcode: Int,
                                        owner: String,
                                        methodName: String,
                                        descriptor: String,
                                        isInterface: Boolean,
                                    ) {
                                        // Constructors always flow to the stubs (they exist as
                                        // verification targets; neutering <init> breaks verification).
                                        // Everything else: pass through when the host stub implements
                                        // it — the recording runs; otherwise neuter safely.
                                        // (also the ones of other Android classes the stand-ins do not have, and those a class of
                                        // the extension inherits from one: a missing call is an error no extension expects)
                                        if (methodName != "<init>" && opcode != Opcodes.INVOKESPECIAL && (
                                                if (owner in own) !inheritedResolves(own, owner, methodName, descriptor, wantMethod = true)
                                                else (isUIClass(owner) || isAndroid(owner)) && !memberResolves(owner, methodName, descriptor, wantMethod = true)) ||
                                            methodName != "<init>" && opcode == Opcodes.INVOKESPECIAL && owner !in own && isAndroid(owner) &&
                                            !memberResolves(owner, methodName, descriptor, wantMethod = true)
                                        ) {
                                            val argTypes = Type.getArgumentTypes(descriptor)
                                            val retType = Type.getReturnType(descriptor)

                                            for (i in argTypes.indices.reversed()) {
                                                popType(argTypes[i])
                                            }
                                            if (opcode != Opcodes.INVOKESTATIC) {
                                                super.visitInsn(Opcodes.POP)
                                            }
                                            pushDefault(retType)
                                            return
                                        }

                                        var newOpcode = opcode
                                        var newOwner = owner
                                        var newDesc = descriptor

                                        if (owner == "java/lang/Runtime" && (methodName == "exec" || methodName == "loadLibrary" || methodName == "load" || methodName == "exit" || methodName == "halt")) {
                                            newOpcode = Opcodes.INVOKESTATIC
                                            newOwner = "com/cncverse/stremiobridge/plugin/PluginSandboxStubs"
                                            newDesc = descriptor.replace("(", "(Ljava/lang/Runtime;")
                                        } else if (owner == "java/lang/System" && (methodName == "exit" || methodName == "loadLibrary" || methodName == "load" || methodName == "setSecurityManager")) {
                                            // static call — same descriptor, just a different owner
                                            newOwner = "com/cncverse/stremiobridge/plugin/PluginSandboxStubs"
                                        }

                                        val realName = fixMethodName(methodName).let { if (newOwner in own || '_' !in it) it else hostName(newOwner, it, newDesc) }
                                        super.visitMethodInsn(newOpcode, newOwner, realName, newDesc, isInterface)
                                    }

                                    override fun visitFieldInsn(opcode: Int, owner: String, name: String, descriptor: String) {
                                        if (owner !in own && isAndroid(owner) &&
                                            !memberResolves(owner, name, descriptor, wantMethod = false)
                                        ) {
                                            val type = Type.getType(descriptor)
                                            when (opcode) {
                                                Opcodes.GETSTATIC -> pushDefault(type)
                                                Opcodes.PUTSTATIC -> popType(type)
                                                Opcodes.GETFIELD -> {
                                                    super.visitInsn(Opcodes.POP)
                                                    pushDefault(type)
                                                }
                                                Opcodes.PUTFIELD -> {
                                                    popType(type)
                                                    super.visitInsn(Opcodes.POP)
                                                }
                                            }
                                            return
                                        }
                                        super.visitFieldInsn(opcode, owner, name, descriptor)
                                    }
                                }
                            }
                        }
                        ClassReader(bytes).accept(visitor, if (frames) ClassReader.SKIP_FRAMES else 0)
                        zos.write(writer.toByteArray())
                    } else {
                        zos.write(bytes)
                    }
                    zos.closeEntry()
                }
        }
        jarFile.delete()
        tempFile.renameTo(jarFile)
    }

    /** dex2jar mangles inline-class method names by replacing '-' with '_'. */
    private fun fixMethodName(name: String): String {
        return when (name) {
            "constructor_impl" -> "constructor-impl"
            "box_impl" -> "box-impl"
            "unbox_impl" -> "unbox-impl"
            "isSuccess_impl" -> "isSuccess-impl"
            "isFailure_impl" -> "isFailure-impl"
            "getOrNull_impl" -> "getOrNull-impl"
            "exceptionOrNull_impl" -> "exceptionOrNull-impl"
            else -> name
        }
    }
}

/** Guards injected by [PluginBytecodeTransformer] — keep the signatures referenced there. */
object PluginSandboxStubs {
    @JvmStatic
    fun exec(runtime: Runtime, command: String): Process? {
        ServerState.warn("Plugin sandbox: blocked Runtime.exec($command)")
        return null
    }

    @JvmStatic
    fun exec(runtime: Runtime, cmdarray: Array<String>): Process? {
        ServerState.warn("Plugin sandbox: blocked Runtime.exec(${cmdarray.joinToString().take(80)})")
        return null
    }

    @JvmStatic
    fun exec(runtime: Runtime, cmdarray: Array<String>, envp: Array<String>?): Process? = exec(runtime, cmdarray)

    @JvmStatic
    fun exec(runtime: Runtime, cmdarray: Array<String>, envp: Array<String>?, dir: File?): Process? = exec(runtime, cmdarray)

    @JvmStatic
    fun exec(runtime: Runtime, command: String, envp: Array<String>?): Process? = exec(runtime, command)

    @JvmStatic
    fun exec(runtime: Runtime, command: String, envp: Array<String>?, dir: File?): Process? = exec(runtime, command)

    @JvmStatic
    fun loadLibrary(runtime: Runtime, libname: String) {
        ServerState.warn("Plugin sandbox: blocked Runtime.loadLibrary($libname)")
    }

    @JvmStatic
    fun load(runtime: Runtime, filename: String) {
        ServerState.warn("Plugin sandbox: blocked Runtime.load($filename)")
    }

    @JvmStatic
    fun exit(runtime: Runtime, status: Int) {
        ServerState.warn("Plugin sandbox: blocked Runtime.exit($status)")
    }

    @JvmStatic
    fun halt(runtime: Runtime, status: Int) {
        ServerState.warn("Plugin sandbox: blocked Runtime.halt($status)")
    }

    @JvmStatic
    fun exit(status: Int) {
        ServerState.warn("Plugin sandbox: blocked System.exit($status)")
    }

    @JvmStatic
    fun loadLibrary(libname: String) {
        ServerState.warn("Plugin sandbox: blocked System.loadLibrary($libname)")
    }

    @JvmStatic
    fun load(filename: String) {
        ServerState.warn("Plugin sandbox: blocked System.load($filename)")
    }

    @JvmStatic
    fun setSecurityManager(s: SecurityManager?) {
        ServerState.warn("Plugin sandbox: blocked System.setSecurityManager()")
    }
}
