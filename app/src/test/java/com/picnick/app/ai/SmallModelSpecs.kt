package com.picnick.app.ai

import org.robolectric.util.ReflectionHelpers

/** 正式規格換上測試檔案的確切大小；大小不符的檔案仍然不會就緒。 */
internal fun smallModelSpecs(vision: Int, text: Int, tokenizer: Int): List<ModelArtifactSpec> {
    val sizes = mapOf("vision" to vision, "text" to text, "tokenizer" to tokenizer)
    return ModelManager.DEFAULT_SPECS.map { it.copy(expectedSizeBytes = sizes.getValue(it.id).toLong()) }
}

/** 供 App 自行建立、無法從建構子傳入規格的 [ModelManager] 使用。 */
internal fun ModelManager.useSpecs(specs: List<ModelArtifactSpec>) =
    ReflectionHelpers.setField(this, "specs", specs)
