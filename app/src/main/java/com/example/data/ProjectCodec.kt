package com.example.data

import com.example.model.SonoraProject
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory

object ProjectCodec {
    private val moshi: Moshi = Moshi.Builder()
        .addLast(KotlinJsonAdapterFactory())
        .build()

    private val adapter = moshi.adapter(SonoraProject::class.java).indent("  ")

    fun encode(project: SonoraProject): String = adapter.toJson(project)

    fun decode(json: String): SonoraProject? = runCatching {
        adapter.fromJson(json)
    }.getOrNull()
}
