// SPDX-License-Identifier: AGPL-3.0-or-later
// Gallery-only renderer adaptation from upstream Camera68Hooks (f451d6e).
package btm.m.os4.systemuihook

import android.content.SharedPreferences
import android.os.Build
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.function.Supplier
import java.io.File

class GalleryWatermarkHooks(
    private val module: XposedModule,
    private val preferences: Supplier<SharedPreferences?>,
) {
    private val installed = mutableSetOf<Method>()
    private val scheduledClasses = java.util.Collections.newSetFromMap(
        java.util.WeakHashMap<Class<*>, Boolean>(),
    )
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())

    @Synchronized
    fun onClassLoaded(type: Class<*>) {
        if (!scheduledClasses.add(type)) return
        val loader = type.classLoader ?: return
        // Resolve renderer methods after ClassLoader has returned to ART.
        handler.post { installWatermarkHooks(loader) }
    }
    // Gallery keeps its existing independent switch; camera version/master gates
    // must not disable rendering inside MediaEditor.
    private fun enabled() = preferences.get()?.getBoolean("gallery_all_watermarks", true) ?: true
    fun installWatermarkHooks(loader: ClassLoader) {
        for (name in listOf("bv.a", "eo0.b")) optional("watermark-identity:$name") {
            val source = Class.forName(name, false, loader).getDeclaredMethod("a")
            val pair = source.returnType.getDeclaredConstructor(Any::class.java, Any::class.java)
            hook(source, "watermark-identity") { result, _, _ ->
                val model = customWatermarkModel()
                if (!enabled() || model.isBlank()) result
                else pair.newInstance(watermarkBrand(model), nativeWatermarkSeries())
            }
        }
        // These methods update BOTH the logo image selector and model text.
        // Keep the native resource paths/colors; only pass the selected identity.
        for ((name, method) in listOf("com.xiaomi.cam.watermark.a" to "J0", "mm0.a" to "F")) {
            optional("watermark-template:$name") {
                val target = Class.forName(name, false, loader).getDeclaredMethod(
                    method, String::class.java, String::class.java, Boolean::class.javaPrimitiveType,
                )
                synchronized(installed) {
                    if (target !in installed) {
                        module.hook(target).setPriority(XposedInterface.PRIORITY_HIGHEST)
                            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .setId("camera2090:watermark-template:$name")
                            .intercept { chain ->
                                val args = runCatching {
                                    val model = customWatermarkModel()
                                    if (!enabled() || model.isBlank()) null else chain.args.toTypedArray().also {
                                        it[0] = watermarkBrand(model)
                                        it[1] = nativeWatermarkSeries()
                                    }
                                }.getOrNull()
                                if (args == null) chain.proceed() else chain.proceed(args)
                            }
                        installed.add(target)
                        log("Installed watermark-template: $target")
                    }
                }
            }
        }
        optional("watermark-device-model") {
            val device = Class.forName("Pe.b", false, loader)
            hook(device.getDeclaredMethod("z"), "watermark-brand") { result, _, _ ->
                val custom = customWatermarkModel()
                if (!enabled() || custom.isBlank()) result else watermarkBrand(custom)
            }
            hook(device.getDeclaredMethod("A"), "watermark-model") { result, _, _ ->
                val custom = customWatermarkModel()
                if (!enabled() || custom.isBlank()) result else nativeWatermarkSeries().ifBlank { result }
            }
        }
        optional("watermark-model-view") {
            // h() is the template's actual ID; j() only returns WmModelView.
            installWatermarkModelView(loader, "vs.m", "vs.h", "Gg.V", "b", "h", "watermark-model-view")
        }
        // MediaEditor 2.10.x uses the same renderer contract under sm0.l.
        // The class is absent from the camera process, so keep this optional
        // and install it only when the editor feature dex is present.
        optional("editor-watermark-model-view") {
            installWatermarkModelView(loader, "sm0.l", "sm0.h", "kl0.p0", "e", "getId", "editor-watermark-model-view")
        }
        // Installed MediaEditor: same model/text contract, relocated packages and parser.
        optional("editor-watermark-model-view-tm0") {
            installWatermarkModelView(loader, "tm0.l", "tm0.h", "ll0.s0", "b", "getId", "editor-watermark-model-view-tm0")
        }
    }

    private val watermarkSuffixSlots = java.util.WeakHashMap<Any, Boolean>()
    private val watermarkLeicaSlots = java.util.WeakHashMap<Any, Boolean>()
    private val watermarkSuffixMargins = java.util.WeakHashMap<Any, Float>()
    private fun installWatermarkModelView(
        loader: ClassLoader, viewName: String, layoutName: String, translatorName: String,
        parseMethod: String, idMethod: String, hookId: String,
    ) {
        val view = Class.forName(viewName, false, loader)
        val update = view.getDeclaredMethod(
            "o", String::class.java, String::class.java,
            Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
        )
        val getId = view.getMethod(idMethod)
        val setText = view.getMethod("n", String::class.java)
        // B retains the original template format after @model=; A is text_upper.
        val format = view.getDeclaredField("B").apply { isAccessible = true }
        val uppercase = view.getDeclaredField("A").apply { isAccessible = true }
        val margin = view.getField("e")
        fun render(obj: Any) {
            if (!enabled()) return
            val selected = customWatermarkModel()
            if (selected.isBlank()) return
            val pattern = format.get(obj) as? String ?: return
            val brand = watermarkBrand(selected)
            val text = splitCameraWatermarkModel(
                watermarkSeries(selected), cameraWatermarkSuffixMask(preferences.get(), brand),
            )
            val separateSuffix = synchronized(watermarkSuffixSlots) { watermarkSuffixSlots[obj] == true }
            val rendered = renderCameraWatermarkModel(pattern, brand, text, uppercase.getBoolean(obj), separateSuffix, synchronized(watermarkLeicaSlots) { watermarkLeicaSlots[obj] == true })
            if (pattern.contains("@{versionName}") && !pattern.contains("@{series}")) {
                synchronized(watermarkSuffixMargins) {
                    val original = watermarkSuffixMargins.getOrPut(obj) { margin.getFloat(obj) }
                    margin.setFloat(obj, if (text.suffix.isNotEmpty() && separateSuffix) maxOf(original, 8f) else original)
                }
            }
            // An empty suffix produces no native text/outline. Leave enable flags,
            // font references, rect_params and layout spacing owned by the template.
            setText.invoke(obj, rendered.ifBlank { "" })
            val id = getId.invoke(obj) as? String
            reportWatermark("$hookId:$id:$rendered", "Watermark text rendered: view=$hookId, id=$id, text=$rendered")
        }
        hook(update, hookId) { result, obj, _ ->
            if (obj != null) render(obj)
            result
        }
        // Resolve siblings only after the native parser has created the whole row.
        // Some editor templates contain versionName in BOTH model and suffix views.
        // Keep the original B format intact so live preference changes stay reversible.
        val layout = Class.forName(layoutName, false, loader)
        val children = layout.getDeclaredField("k").apply { isAccessible = true }
        val parse = layout.getDeclaredMethod(
            parseMethod, org.json.JSONObject::class.java, Class.forName(translatorName, false, loader),
        )
        synchronized(installed) {
            if (parse !in installed) {
                val translatorPath = Class.forName(translatorName, false, loader).declaredFields
                    .first { it.type == String::class.java }.apply { isAccessible = true }
                module.hook(parse).setId("camera2090:$hookId-layout")
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept { chain ->
                        var added = false
                        val modified = runCatching {
                            if (!enabled()) return@runCatching null
                            val selected = selectedWatermarkIdentity()
                            val split = splitCameraWatermarkModel(selected.model, cameraWatermarkSuffixMask(preferences.get(), selected.brand))
                            if (!split.hasLeica) return@runCatching null
                            val directory = File(translatorPath.get(chain.getArg(1)) as String).parentFile?.canonicalFile ?: return@runCatching null
                            val app = Class.forName("android.app.ActivityThread").getMethod("currentApplication").invoke(null) as? android.app.Application
                                ?: return@runCatching null
                            val allowed = listOfNotNull(File(app.applicationInfo.dataDir), app.getExternalFilesDir(null))
                                .any { directory.path.startsWith(it.canonicalPath + File.separator) }
                            if (!allowed) return@runCatching null
                            val config = org.json.JSONObject(File(directory, "config.json").readText())
                            val row = chain.getArg(0) as org.json.JSONObject
                            val rows = row.optJSONArray("childViews") ?: return@runCatching null
                            val main = (0 until rows.length()).mapNotNull { rows.optJSONObject(it) }
                                .firstOrNull { it.optString("text").contains("@{series}") } ?: return@runCatching null
                            val font = config.optJSONObject("wmRes")?.optJSONObject("fonts")?.optJSONObject(main.optString("font_ref"))
                                ?: return@runCatching null
                            val size = font.optDouble("size", 30.0).toFloat().takeIf { it.isFinite() && it > 0f } ?: return@runCatching null
                            val color = font.optString("color", "@foreground=0")
                            val index = color.takeIf { it.startsWith("@foreground=") }?.substringAfter('=')?.toIntOrNull()
                            val backgrounds = config.optJSONObject("wmRes")?.optJSONArray("background")
                            if (index != null && (backgrounds == null || (0 until backgrounds.length()).any {
                                    index !in 0 until (backgrounds.optJSONObject(it)?.optJSONArray("foreground")?.length() ?: 0)
                                })) return@runCatching null
                            val changed = addCameraLeicaSuffix(row, split.byLeica, size, color) ?: return@runCatching null
                            if (split.byLeica) CameraWatermarkGlyph.materialize(directory)
                            chain.args.toTypedArray().also { it[0] = changed; added = true }
                        }.onFailure { log("$hookId by Leica layout: $it") }.getOrNull()
                        val result = if (modified == null) chain.proceed() else chain.proceed(modified)
                        runCatching {
                            val models = (children.get(chain.thisObject) as? List<*>)?.filterNotNull()?.filter(view::isInstance).orEmpty()
                            val hasSuffix = models.any {
                                val pattern = format.get(it) as? String ?: ""
                                pattern.contains("@{versionName}") && !pattern.contains("@{series}")
                            }
                            synchronized(watermarkSuffixSlots) { models.forEach { watermarkSuffixSlots[it] = hasSuffix } }
                            synchronized(watermarkLeicaSlots) { models.forEach { watermarkLeicaSlots[it] = added } }
                            models.forEach(::render)
                        }.onFailure { log("$hookId layout rendering: $it") }
                        result
                    }
                installed.add(parse)
            }
        }
    }

    private val reportedWatermarks = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private fun reportWatermark(key: String, message: String) {
        if (reportedWatermarks.add(key)) log(message)
    }

    private fun selectedWatermarkIdentity() = resolveCameraWatermarkIdentity(
        preferences.get()?.getString(CAMERA_WATERMARK_BRAND, "").orEmpty(),
        preferences.get()?.getString(KEY_GALLERY_CUSTOM_MODEL, "").orEmpty(),
        cameraSystemMarketName(), Build.BRAND,
    )
    // The stock image selector treats one exact Ultra identity as a full composite
    // logo. Our separate nodes own model + suffixes, so never select that composite.
    private fun nativeWatermarkSeries() = selectedWatermarkIdentity().model
        .replace(Regex("\\s+by\\s+Leica$", RegexOption.IGNORE_CASE), "")
    private fun customWatermarkModel() = selectedWatermarkIdentity().fullName
    private fun watermarkBrand(model: String) = selectedWatermarkIdentity().brand.uppercase(java.util.Locale.ROOT)
    private fun watermarkSeries(model: String) = selectedWatermarkIdentity().model


    private fun hook(method: Method, id: String, transform: (Any?, Any?, List<Any?>) -> Any?) {
        synchronized(installed) {
            if (method in installed) return
            check(!Modifier.isAbstract(method.modifiers)) { "Abstract camera gate: $method" }
            method.isAccessible = true
            module.hook(method).setPriority(XposedInterface.PRIORITY_HIGHEST)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId("camera2090:$id:${method.declaringClass.name}")
                .intercept { chain ->
                    val result = chain.proceed()
                    if (!enabled()) return@intercept result
                    // Installation/transform failure must not rerun the original.
                    runCatching { transform(result, chain.thisObject, chain.args) }
                        .onFailure { log("$id failed: ${it.javaClass.simpleName}") }.getOrDefault(result)
                }
            installed.add(method)
            log("Installed $id: ${method.toGenericString()}")
        }
    }


    private inline fun optional(id: String, block: () -> Unit) {
        runCatching(block).onFailure { log("$id unavailable: $it") }
    }

    private fun log(message: String) {
        HookModuleLogger.log(module, ModuleLog.INFO, "GalleryWatermark", message)
    }
}
