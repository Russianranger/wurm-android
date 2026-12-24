package io.github.russianranger.wurmlauncher

import java.io.*
import java.nio.file.Files
import java.nio.file.StandardCopyOption.*
import java.security.MessageDigest
import java.util.*
import java.util.jar.JarFile
import java.util.zip.ZipInputStream

/** Caller holds the side's session ownership and native process/file lock. Lives inside its runtime,
 * so server checkpoints/export/restore include the manifest, disabled files and mod-created databases. */
class ModStore(val runtime: File, val side: String, private val moved: (Int) -> Unit = {}) {
    /** [files] is the current inventory. [shipped] keeps the non-code hashes of the imported release,
     * so an update can tell its data from what the mod or player changed; empty in older manifests. */
    data class Entry(val name: String, val side: String, val version: String, val enabled: Boolean,
        val files: Map<String,String>, val properties: Map<String,String>, val shipped: Map<String,String> = emptyMap())
    private val home = File(runtime,"android-mods")
    private val manifest = File(home,"manifest.properties")
    private val journal = File(home,"transaction.properties")
    val loader = File(home,"loader/modlauncher.jar")
    private val clientLoaderSettings = File(home,"client-loader.properties")
    val loaderVersion get() = if(side=="server") "0.47" else "0.15"
    init { require(side in listOf("server","client")) }

    fun entries(): List<Entry> = decode(readProperties(manifest))
    fun loaderInstalled() = loader.isFile && sha(loader)==if(side=="server") SERVER_LOADER_SHA else CLIENT_LOADER_SHA
    fun clientLoaderEnabled() = side=="client" && readProperties(clientLoaderSettings).getProperty("enabled",loader.isFile.toString()).toBoolean()
    fun setClientLoaderEnabled(enabled: Boolean) {
        require(side=="client"); recover()
        if(enabled) check(loaderInstalled()) { "Import Ago's client loader 0.15 ZIP first." }
        else check(entries().none { it.enabled }) { "Turn off the client mods before turning off their loader." }
        atomic(clientLoaderSettings,encodeProperties(Properties().apply { setProperty("enabled",enabled.toString()) }))
    }
    fun recover() {
        if (journal.isFile) resume()
        home.listFiles().orEmpty().filter { it.isDirectory && (it.name.startsWith("import-") || it.name.startsWith("removed-")) }.forEach { it.deleteRecursively() }
    }
    private fun resume() {
        val p=readProperties(journal)
        val next=Properties().apply { load(Base64.getDecoder().decode(p.getProperty("manifest")).inputStream()) }
        decode(next) // Validate before completing any movement.
        val count=p.getProperty("moves").toInt().also { require(it in 0..512) }
        val moves=List(count) { ownedPath(p.getProperty("$it.from")) to ownedPath(p.getProperty("$it.to")) }
        // Moves ran strictly in order. An update refills paths it emptied first, so an existing
        // source alone proves nothing: the last missing one shows how far the earlier owner got.
        val done=moves.indexOfLast { (from,_) -> !from.exists() }
        moves.forEachIndexed { index,(from,to) ->
            check(to.exists()==(index<=done)) { "Ambiguous interrupted mod move. Keep the working export; inspect ${from.name}." }
            if (index>done) { to.parentFile!!.mkdirs(); Files.move(from.toPath(),to.toPath(),ATOMIC_MOVE) }
        }
        atomic(manifest,encodeProperties(next)); check(journal.delete())
    }

    /** Supports an Ago mods/ directory, its contents, or one enclosing release folder. */
    fun importZip(input: InputStream): String {
        recover(); home.mkdirs()
        val stage=File(home,"import-${UUID.randomUUID()}").apply { check(mkdirs()) }
        try {
            unzip(input,stage)
            val root=releaseRoot(stage)
            if (File(root,"modlauncher.jar").isFile) {
                val jar=File(root,"modlauncher.jar")
                require(sha(jar)==if(side=="server") SERVER_LOADER_SHA else CLIENT_LOADER_SHA) { "Use Ago's $side-modlauncher-$loaderVersion.zip for this side." }
                loader.parentFile!!.mkdirs()
                atomic(loader,jar.readBytes())
                if(side=="client") setClientLoaderEnabled(true)
                return "${side.replaceFirstChar { it.uppercase() }} loader $loaderVersion installed. Optional bundled mods were not activated. Import individual mod ZIPs next."
            }
            val before=entries()
            val descriptors=root.listFiles().orEmpty().filter { it.isFile && it.name.endsWith(".properties") }
            require(descriptors.isNotEmpty()) { "No mod descriptors found. Import an Ago mod ZIP containing mods/name.properties and mods/name/name.jar." }
            require(before.size+descriptors.size<=100) { "Maximum 100 imported mods per side." }
            val imported=descriptors.sortedBy { it.name }.map { descriptor ->
                val name=descriptor.name.removeSuffix(".properties"); validName(name)
                require(before.none { it.name.equals(name,true) }) { "$name is already imported. Nothing was changed. Use Update beside it to install this version." }
                require(!File(runtime,"mods/$name").exists() && !File(runtime,"mods/$name.properties").exists() && !File(runtime,"mods/$name.config").exists()) { "Unmanaged files already occupy $name. Use a clean runtime or export them first." }
                inspect(root,name)
            }
            val names=imported.map { it.name }.toSet()
            require(root.listFiles().orEmpty().all { documentation(it.name) || it.name in names || it.name.removeSuffix(".properties").removeSuffix(".config") in names }) { "ZIP contains files outside its mod directories. No runtime files were replaced." }
            val moves=imported.flatMap { e -> units(e.name).mapNotNull { unit ->
                File(root,unit).takeIf { it.exists() }?.let { it to File(home,"disabled/${e.name}/$unit") }
            } }
            transition(before+imported,moves)
            return "Imported ${imported.joinToString { it.name }} disabled. Enable each mod when ready to test."
        } finally { if (!journal.exists()) stage.deleteRecursively() }
    }

    /** Install another version of one imported mod. Its code is replaced, and it stays switched on or
     * off as it was. The player's settings and files the mod has changed or created are carried over. */
    fun update(name: String, input: InputStream, releaseSettings: Boolean): String {
        recover(); val before=entries(); val old=before.single { it.name==name }
        val stage=File(home,"import-${UUID.randomUUID()}").apply { check(mkdirs()) }
        try {
            unzip(input,stage)
            val root=releaseRoot(stage)
            val found=root.listFiles().orEmpty().filter { it.isFile && it.name.endsWith(".properties") }.map { it.name.removeSuffix(".properties") }.sorted()
            require(name in found) { if(found.isEmpty()) "This ZIP is not a mod release. Nothing was changed." else "This ZIP contains ${found.joinToString()}, not $name. Nothing was changed." }
            val release=inspect(root,name)
            val live=folder(old)
            val kept=mutableListOf<String>()
            fun keep(path: String) { File(live,path).copyTo(File(root,path),overwrite=true); kept+=path }
            if(!releaseSettings && File(live,"$name.config").isFile) keep("$name.config")
            inventory(live,listOf(File(live,name)).filter { it.exists() }).filterKeys { !code(name,it) }.forEach { (path,hash) ->
                // Unchanged release data belongs to the old version. Everything else is the player's.
                if(old.shipped[path]!=hash && release.files[path]!=hash) keep(path)
            }
            val merged=runCatching { inspect(root,name) }.getOrElse { throw IllegalStateException("The saved settings of $name don't fit this version (${it.message}). Nothing was changed. Update again with the settings from the ZIP.",it) }
            val next=before.map { if(it.name==name) merged.copy(enabled=old.enabled,shipped=release.shipped) else it }
            validateDependencies(next)
            val removed=File(home,"removed-${UUID.randomUUID()}")
            transition(next,units(name).filter { File(live,it).exists() }.map { File(live,it) to File(removed,it) } +
                units(name).filter { File(root,it).exists() }.map { File(root,it) to File(live,it) })
            removed.deleteRecursively()
            val others=found-name
            return "$name updated: ${old.version} → ${merged.version}, ${if(old.enabled) "enabled" else "disabled"}." +
                (if(kept.isEmpty()) "" else " Kept: ${kept.joinToString(limit=4)}.") +
                (if(others.isEmpty()) "" else " Also in this ZIP, not changed: ${others.joinToString()}.")
        } finally { if (!journal.exists()) stage.deleteRecursively() }
    }

    /** Works for a damaged mod too. World content it created is part of the world, not of the mod. */
    fun remove(name: String): String {
        recover(); val before=entries(); val old=before.single { it.name==name }
        val next=before.filter { it.name!=name }
        validateDependencies(next)
        val removed=File(home,"removed-${UUID.randomUUID()}")
        transition(next,units(name).filter { File(folder(old),it).exists() }.map { File(folder(old),it) to File(removed,it) })
        removed.deleteRecursively(); File(home,"disabled/$name").delete() // Only when empty.
        return "$name removed."
    }

    /** Supports an Ago mods/ directory, its contents, or one enclosing release folder. */
    private fun releaseRoot(stage: File): File {
        var root=stage
        repeat(3) {
            val list=root.listFiles().orEmpty().filterNot { documentation(it.name) }
            if (File(root,"modlauncher.jar").isFile || list.any { it.isFile && it.name.endsWith(".properties") }) return@repeat
            root=when {
                File(root,"mods").isDirectory -> File(root,"mods")
                list.size==1 && list[0].isDirectory -> list[0]
                else -> root
            }
        }
        return root
    }

    /** Checks one staged mod completely before any of it can become part of the runtime. */
    private fun inspect(root: File, name: String): Entry {
        val props=effective(root,name)
        val classname=props.getProperty("classname") ?: error("$name: missing classname")
        require(classname.matches(Regex("[A-Za-z_$][A-Za-z0-9_$.]*"))) { "$name: invalid classname" }
        val cp=props.getProperty("classpath", "$name.jar").split(',').map { it.trim().also(::validPath) }
        val jars=cp.map { File(root,"$name/$it") }
        require(jars.all { it.isFile && it.extension=="jar" }) { "$name: missing classpath JAR. Keep its complete release ZIP." }
        var main: ByteArray?=null; var version="unknown"
        jars.forEach { file -> JarFile(file).use { jar ->
            jar.getJarEntry(classname.replace('.','/')+".class")?.let { cls ->
                check(main==null) { "$name: duplicate entry class" }; main=jar.getInputStream(cls).use { it.readBytes() }
                version=jar.manifest?.mainAttributes?.getValue("Implementation-Version") ?: "unknown"
            }
        } }
        val bytecode=requireNotNull(main) { "$name: entry class not found" }
        val text=bytecode.toString(Charsets.ISO_8859_1)
        val opposite=if(side=="server") "WurmClientMod" else "WurmServerMod"
        require(!text.contains(opposite)) { "$name belongs to the other side. Use its ${if(side=="server") "Client" else "Server"} import button." }
        require(text.contains(if(side=="server") "WurmServerMod" else "WurmClientMod")) { "$name uses an unrecognized/legacy mod interface; needs compatibility review." }
        require(side=="client" || !props.getProperty("sharedClassLoader","false").toBoolean()) { "$name requires a shared server classloader; deferred for this test." }
        val paths=units(name).map { File(root,it) }.filter { it.exists() }
        val files=inventory(root,paths)
        require(files.keys.none { it.endsWith(".dll",true)||it.endsWith(".so",true)||it.endsWith(".exe",true) }) { "$name includes desktop/native code; needs an Android compatibility review." }
        return Entry(name,side,version,false,files,props.stringPropertyNames().associateWith { props.getProperty(it) },files.filterKeys { !code(name,it) })
    }

    fun toggle(name: String, enabled: Boolean) {
        recover(); val before=entries(); val e=before.single { it.name==name }
        if(e.enabled==enabled) return
        val source=folder(e); val target=folder(e.copy(enabled=enabled))
        if(enabled) checkJars(e,source) // Switching a damaged mod off must always be possible.
        val paths=units(name).map { File(source,it) }.filter { it.exists() }
        // Capture files created within the owned folder/config by the running mod before disabling it.
        // Code keeps its imported hashes, so damage stays visible instead of becoming the new truth.
        val updated=e.copy(enabled=enabled,files=e.files.filterKeys { code(name,it) }+inventory(source,paths).filterKeys { !code(name,it) })
        val next=before.map { if(it.name==name) updated else it }
        validateDependencies(next)
        transition(next,paths.map { it to File(target,it.relativeTo(source).invariantSeparatorsPath) })
    }

    fun validate(): List<Entry> {
        recover(); val all=entries()
        all.filter { it.enabled }.forEach { checkJars(it,folder(it)) }
        val owned=all.filter { it.enabled }.flatMap { units(it.name) }.toSet()
        val unknown=File(runtime,"mods").listFiles().orEmpty().filter { it.name !in owned && (it.isFile || it.walkTopDown().any { f->f.isFile }) }
        check(unknown.isEmpty()) { "Unmanaged active mod files: ${unknown.joinToString { it.name }}. Import through Mods before launching." }
        validateDependencies(all)
        if(all.any { it.enabled } || clientLoaderEnabled()) check(loaderInstalled()) { "Import Ago's $side loader $loaderVersion ZIP in Mods first." }
        if(side=="client" && all.any { it.enabled }) check(clientLoaderEnabled()) { "Enable the client loader in Mods before starting enabled client mods." }
        return all
    }
    /** Why this mod can't be used, if its imported code is no longer intact. */
    fun damage(e: Entry): String? = try { checkJars(e,folder(e)); null } catch(problem: Exception) { problem.message ?: problem.toString() }

    fun report(): String = buildString {
        appendLine("MOD_MANIFEST side=$side runtime=$runtime")
        appendLine("${side.replaceFirstChar { it.uppercase() }} loader installed=${loaderInstalled()} version=$loaderVersion${if(side=="client") "; enabled=${clientLoaderEnabled()}" else ""}")
        appendLine("Pending transaction=${journal.exists()}")
        entries().forEach { e ->
            appendLine("${e.name} version=${e.version} enabled=${e.enabled} destination=${if(e.enabled) "mods" else "android-mods/disabled/${e.name}"}")
            damage(e)?.let { appendLine("  DAMAGED $it") }
            e.files.forEach { (path,hash)->appendLine("  $hash $path") }
        }
    }

    private fun folder(e: Entry)=if(e.enabled) File(runtime,"mods") else File(home,"disabled/${e.name}")
    private fun effective(root: File, name: String): Properties {
        val p=Properties(); val jar=File(root,"$name/$name.jar")
        var template: ByteArray?=null
        if(jar.isFile) JarFile(jar).use { j ->
            val base="META-INF/org.gotti.wurmunlimited.modloader/$name"
            j.getJarEntry("$base.properties")?.let { j.getInputStream(it).use { input -> p.load(input) } }
            j.getJarEntry("$base.config")?.let { template=j.getInputStream(it).use { input -> input.readBytes() } }
        }
        p.putAll(readProperties(File(root,"$name.properties")))
        val config=File(root,"$name.config")
        if(config.isFile) p.putAll(readProperties(config))
        else template?.inputStream()?.use { p.load(it) }
        return p
    }
    private fun structural(p: Map<String,String>)=p.filterKeys {
        it=="classname" || it=="classpath" || it=="sharedClassLoader" || it.startsWith("depend.")
    }
    private fun checkJars(e: Entry, root: File) {
        e.files.filterKeys { code(e.name,it) }.forEach { (path,hash) ->
            check(File(root,path).isFile && sha(File(root,path))==hash) { "${e.name}: imported code/descriptor changed at $path. Use Update with its ZIP, switch it off, or remove it." }
        }
        val effective=effective(root,e.name)
        check(structural(e.properties)==structural(effective.stringPropertyNames().associateWith { effective.getProperty(it) })) {
            "${e.name}: classpath/dependency configuration changed. Use Update with its ZIP, switch it off, or remove it."
        }
        val extra=File(root,e.name).walkTopDown().filter { it.isFile && it.extension.equals("jar",true) && it.relativeTo(root).invariantSeparatorsPath !in e.files }.toList()
        check(extra.isEmpty()) { "${e.name}: untracked JARs need review before launch." }
    }
    private fun validateDependencies(all: List<Entry>) {
        val enabled=all.filter { it.enabled }.associateBy { it.name }
        enabled.values.forEach { e ->
            val required=listOf("depend.requires","depend.import").flatMap { e.properties[it].orEmpty().split(',') }.map { it.trim() }.filter { it.isNotEmpty() }
            required.forEach { dependency ->
                val name=dependency.substringBefore('@')
                check(name=="modloader" || name in enabled) { "${e.name} requires $dependency. Enable its dependency first (or disable dependent mods first)." }
                // The upstream resolver validates exact version expressions during startup.
            }
            e.properties["depend.conflicts"].orEmpty().split(',').map { it.trim().substringBefore('@') }.filter { it.isNotEmpty() }.forEach {
                check(it !in enabled) { "${e.name} conflicts with $it. Disable one first." }
            }
            check(!e.properties.values.any { it.contains("scriptrunner",true) } && e.name!="scriptrunner") { "ScriptRunner needs a Java 17 script engine; it is not supported in this test." }
        }
    }
    private fun transition(next: List<Entry>, moves: List<Pair<File,File>>) {
        val freed=moves.map { it.first }.toSet() // An update moves the old version away before the new one arrives.
        moves.forEach { (from,to)->check(from.exists() && (!to.exists() || to in freed)) { "Mod destination already occupied: ${to.name}" } }
        home.mkdirs()
        val p=Properties().apply {
            setProperty("manifest",Base64.getEncoder().encodeToString(encodeProperties(encode(next))))
            setProperty("moves",moves.size.toString())
            moves.forEachIndexed { i,(from,to)->
                setProperty("$i.from",from.relativeTo(runtime).invariantSeparatorsPath)
                setProperty("$i.to",to.relativeTo(runtime).invariantSeparatorsPath)
            }
        }
        atomic(journal,encodeProperties(p))
        moves.forEachIndexed { i,(from,to)-> to.parentFile!!.mkdirs(); Files.move(from.toPath(),to.toPath(),ATOMIC_MOVE); moved(i) }
        atomic(manifest,encodeProperties(encode(next))); check(journal.delete())
    }
    private fun encode(entries: List<Entry>)=Properties().apply {
        setProperty("format","1"); setProperty("side",side); setProperty("count",entries.size.toString())
        entries.forEachIndexed { i,e ->
            setProperty("$i.name",e.name); setProperty("$i.side",e.side); setProperty("$i.version",e.version); setProperty("$i.enabled",e.enabled.toString())
            setProperty("$i.files",e.files.size.toString())
            e.files.entries.sortedBy { it.key }.forEachIndexed { j,(path,sha)->setProperty("$i.file.$j",path); setProperty("$i.sha.$j",sha) }
            e.shipped.entries.sortedBy { it.key }.forEachIndexed { j,(path,sha)->setProperty("$i.shipped.$j.path",path); setProperty("$i.shipped.$j.sha",sha) }
            e.properties.forEach { (k,v)->setProperty("$i.property.$k",v) }
        }
    }
    private fun decode(p: Properties): List<Entry> {
        if(p.isEmpty) return emptyList()
        require(p.getProperty("format")=="1" && p.getProperty("side")==side) { "Unsupported mod manifest or wrong side" }
        val count=p.getProperty("count").toInt().also { require(it in 0..100) }
        return List(count) { i ->
            val name=p.getProperty("$i.name").also(::validName)
            require(p.getProperty("$i.side")==side)
            val files=(0 until p.getProperty("$i.files").toInt().also { require(it in 1..10000) }).associate { j ->
                val path=p.getProperty("$i.file.$j").also(::validPath)
                require(path in units(name) || path.startsWith("$name/"))
                path to p.getProperty("$i.sha.$j").also { require(it.matches(Regex("[a-f0-9]{64}"))) }
            }
            val shipped=generateSequence(0) { it+1 }.takeWhile { p.getProperty("$i.shipped.$it.path")!=null }
                .associate { j -> p.getProperty("$i.shipped.$j.path") to requireNotNull(p.getProperty("$i.shipped.$j.sha")) }
            Entry(name,side,p.getProperty("$i.version"),p.getProperty("$i.enabled").toBooleanStrict(),files,
                p.stringPropertyNames().filter { it.startsWith("$i.property.") }.associate { it.removePrefix("$i.property.") to p.getProperty(it) },shipped)
        }.also { require(it.map { e->e.name.lowercase(Locale.ROOT) }.distinct().size==it.size) }
    }
    private fun ownedPath(path: String): File {
        validPath(path); require(path.startsWith("mods/") || path.startsWith("android-mods/disabled/") || path.startsWith("android-mods/import-") || path.startsWith("android-mods/removed-"))
        return File(runtime,path).also { require(it.canonicalFile.toPath().startsWith(runtime.canonicalFile.toPath())) }
    }
    private fun inventory(root: File, paths: List<File>): Map<String,String> = paths.flatMap { file ->
        if(file.isDirectory) file.walkTopDown().filter { it.isFile }.toList() else listOf(file)
    }.associate { file ->
        require(file.canonicalFile.toPath().startsWith(root.canonicalFile.toPath()))
        var ancestor=file
        while(ancestor!=root) { require(!Files.isSymbolicLink(ancestor.toPath())); ancestor=ancestor.parentFile }
        val relative=file.relativeTo(root).invariantSeparatorsPath.also(::validPath)
        relative to sha(file)
    }
    private fun unzip(input: InputStream, root: File) {
        var count=0; var bytes=0L; val seen=hashSetOf<String>()
        ZipInputStream(input.buffered()).use { zip ->
            val buffer=ByteArray(65536)
            while(true) {
                val entry=zip.nextEntry ?: break
                require(++count<=10000) { "Mod ZIP has too many entries" }
                val name=entry.name.removeSuffix("/").also(::validPath)
                require(seen.add(name.lowercase(Locale.ROOT))) { "Duplicate ZIP path: $name" }
                val file=File(root,name)
                if(entry.isDirectory) check(file.isDirectory||file.mkdirs()) else {
                    file.parentFile!!.mkdirs()
                    file.outputStream().use { out -> while(true) {
                        if(Thread.currentThread().isInterrupted) throw InterruptedException("Mod import cancelled")
                        val n=zip.read(buffer); if(n<0) break
                        bytes+=n; require(bytes<=512L*1024*1024) { "Mod ZIP exceeds 512 MiB" }
                        check(root.usableSpace>64L*1024*1024) { "Free more internal storage" }; out.write(buffer,0,n)
                    } }
                }; zip.closeEntry()
            }
        }
    }
    companion object {
        const val SERVER_LOADER_SHA="44f7c9adc2dfbe2de45d7bc22a6ef8448549cde3f1f164b5c59a094948e6bacf"
        const val CLIENT_LOADER_SHA="c82b57c119f7b73b57310b3a9ee1114d7eed6ea0b60b5978e35e2749f76d8a72"
        private fun units(name: String)=listOf("$name.properties","$name.config",name)
        private fun code(name: String, path: String)=path.endsWith(".jar",true) || path=="$name.properties"
        private fun documentation(name: String)=name.startsWith("README",true)||name.startsWith("LICENSE",true)||name.startsWith("CHANGELOG",true)||name.startsWith("NOTICE",true)
        private fun validName(name: String) { require(name.matches(Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,79}"))) { "Unsupported mod name: $name" } }
        private fun validPath(path: String) { require(path.isNotBlank() && path.length<=1024 && !path.startsWith('/') && ':' !in path && '\\' !in path && path.none { it.isISOControl() } && path.split('/').none { it in listOf("",".","..") }) { "Invalid mod path" } }
        private fun sha(file: File): String {
            val digest=MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input-> val b=ByteArray(65536); while(true) { val n=input.read(b); if(n<0) break; digest.update(b,0,n) } }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
        private fun readProperties(file: File)=Properties().apply { if(file.isFile) file.inputStream().use { load(it) } }
        private fun encodeProperties(p: Properties)=ByteArrayOutputStream().also { p.store(it,"Wurm Android mod manifest") }.toByteArray()
        private fun atomic(file: File, bytes: ByteArray) {
            file.parentFile!!.mkdirs(); val tmp=File(file.parentFile,file.name+".pending")
            FileOutputStream(tmp).use { it.write(bytes); it.fd.sync() }
            Files.move(tmp.toPath(),file.toPath(),ATOMIC_MOVE,REPLACE_EXISTING)
        }
    }
}
