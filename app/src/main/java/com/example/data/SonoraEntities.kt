package com.example.data

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "projects")
data class ProjectEntity(
    @PrimaryKey val id: String,
    val name: String,
    val aspectRatio: String,
    val durationMs: Long,
    val previewAssetId: String,
    val updatedAt: Long,
    val createdAt: Long,
    val manifestJson: String,
)

@Entity(tableName = "templates")
data class TemplateEntity(
    @PrimaryKey val id: String,
    val name: String,
    val subtitle: String,
    val aspectRatio: String,
    val previewAssetId: String,
    val createdAt: Long,
    val projectJson: String,
)
