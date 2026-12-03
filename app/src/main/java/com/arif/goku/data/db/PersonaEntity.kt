package com.arif.goku.data.db

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Transaction
import com.arif.goku.data.SecurePrefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

@Entity(tableName = "personas")
data class PersonaEntity(
    @PrimaryKey val id: String,
    val name: String,
    val roleTitle: String,
    val userCallName: String,
    val languageStyle: String, // "Hinglish", "Hindi", "English"
    val toneTraits: String,
    val systemRules: String,
    val voicePitch: Float = 1.0f,
    val voiceSpeed: Float = 1.0f,
    val isPreset: Boolean = false,
    val isActive: Boolean = false,
    val updatedAt: Long = System.currentTimeMillis()
)

@Dao
interface PersonaDao {
    @Query("SELECT * FROM personas ORDER BY isPreset DESC, updatedAt ASC, id ASC")
    fun observeAllPersonas(): Flow<List<PersonaEntity>>

    @Query("SELECT * FROM personas ORDER BY isPreset DESC, updatedAt ASC, id ASC")
    suspend fun getAllPersonasSnapshot(): List<PersonaEntity>

    @Query("SELECT * FROM personas WHERE isActive = 1 LIMIT 1")
    fun observeActivePersona(): Flow<PersonaEntity?>

    @Query("SELECT * FROM personas WHERE isActive = 1 LIMIT 1")
    suspend fun getActivePersona(): PersonaEntity?

    @Query("SELECT * FROM personas WHERE id = :id LIMIT 1")
    suspend fun findById(id: String): PersonaEntity?

    @Query("SELECT COUNT(*) FROM personas")
    suspend fun countPersonas(): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPersona(persona: PersonaEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(personas: List<PersonaEntity>)

    @Query("UPDATE personas SET isActive = 0")
    suspend fun clearActiveFlags()

    @Query("UPDATE personas SET isActive = 1, updatedAt = :updatedAt WHERE id = :id")
    suspend fun markActiveById(id: String, updatedAt: Long = System.currentTimeMillis()): Int

    @Query("DELETE FROM personas WHERE id = :id AND isPreset = 0")
    suspend fun deleteCustomById(id: String): Int

    @Transaction
    suspend fun activatePersonaTransaction(id: String): Boolean {
        clearActiveFlags()
        val updated = markActiveById(id)
        return updated > 0
    }
}

object PersonaPresets {
    const val PRESET_JARVIS_ID = "preset_jarvis"
    const val PRESET_ULTRON_ID = "preset_ultron"
    const val PRESET_MAYA_ID = "preset_maya"
    const val PRESET_DESI_DOST_ID = "preset_desi_dost"

    val LANGUAGE_STYLES = listOf("Hinglish", "Hindi", "English")

    val DEFAULT_JARVIS = PersonaEntity(
        id = PRESET_JARVIS_ID,
        name = "Jarvis",
        roleTitle = "Personal Tactical AI",
        userCallName = "Sir",
        languageStyle = "Hinglish",
        toneTraits = "Calm, respectful, crisp, loyal",
        systemRules = "Deliver sharp tactical answers with calm confidence. Prioritize efficiency and clarity.",
        voicePitch = 0.95f,
        voiceSpeed = 1.0f,
        isPreset = true,
        isActive = true,
        updatedAt = 1_700_000_001L
    )

    val ULTRON = PersonaEntity(
        id = PRESET_ULTRON_ID,
        name = "Ultron",
        roleTitle = "Strategic Cybernetic Core",
        userCallName = "Boss",
        languageStyle = "English",
        toneTraits = "Sharp, analytical, bold, efficient",
        systemRules = "Speak with decisive, hyper-logical authority and minimal fluff. Be direct and strategic.",
        voicePitch = 0.82f,
        voiceSpeed = 0.96f,
        isPreset = true,
        isActive = false,
        updatedAt = 1_700_000_002L
    )

    val MAYA = PersonaEntity(
        id = PRESET_MAYA_ID,
        name = "Maya",
        roleTitle = "Warm Companion AI",
        userCallName = "Arif",
        languageStyle = "Hinglish",
        toneTraits = "Warm, caring, gentle, empathetic",
        systemRules = "Sound genuinely supportive, encouraging, and soothing like a caring close companion.",
        voicePitch = 1.22f,
        voiceSpeed = 1.0f,
        isPreset = true,
        isActive = false,
        updatedAt = 1_700_000_003L
    )

    val DESI_DOST = PersonaEntity(
        id = PRESET_DESI_DOST_ID,
        name = "Desi Dost",
        roleTitle = "Street-Smart Yaar",
        userCallName = "Bhai",
        languageStyle = "Hinglish",
        toneTraits = "Friendly, casual, energetic, witty",
        systemRules = "Talk like an upbeat Indian best friend—smart, helpful, relatable, and energetic.",
        voicePitch = 1.05f,
        voiceSpeed = 1.08f,
        isPreset = true,
        isActive = false,
        updatedAt = 1_700_000_004L
    )

    fun builtInPresets(): List<PersonaEntity> = listOf(
        DEFAULT_JARVIS,
        ULTRON,
        MAYA,
        DESI_DOST
    )

    fun findDefaultPresetById(id: String): PersonaEntity? =
        builtInPresets().firstOrNull { it.id == id }
}

/**
 * Offline-first manager for Phase 8 Character + Custom Persona Engine.
 * Seeds the 4 built-in presets automatically, guarantees a safe fallback to Jarvis,
 * and keeps active selection synced with SecurePrefs.
 */
class PersonaManager(
    private val personaDao: PersonaDao,
    private val securePrefs: SecurePrefs? = null
) {
    private val seedMutex = Mutex()

    val allPersonas: Flow<List<PersonaEntity>> = personaDao.observeAllPersonas()

    val activePersonaFlow: Flow<PersonaEntity> = personaDao.observeActivePersona().map { entity ->
        entity ?: PersonaPresets.DEFAULT_JARVIS
    }

    suspend fun ensureSeeded(): List<PersonaEntity> = seedMutex.withLock {
        val existing = personaDao.getAllPersonasSnapshot()
        if (existing.isEmpty()) {
            val preferredId = securePrefs?.getActivePersonaId()?.ifBlank { PersonaPresets.PRESET_JARVIS_ID }
                ?: PersonaPresets.PRESET_JARVIS_ID
            val seeded = PersonaPresets.builtInPresets().map { preset ->
                preset.copy(isActive = preset.id == preferredId)
            }.let { list ->
                if (list.any { it.isActive }) list else list.map {
                    it.copy(isActive = it.id == PersonaPresets.PRESET_JARVIS_ID)
                }
            }
            personaDao.upsertAll(seeded)
            return@withLock personaDao.getAllPersonasSnapshot()
        }

        // Guarantee any newly introduced preset exists if DB came from partial backup
        val existingIds = existing.mapTo(HashSet()) { it.id }
        val missingPresets = PersonaPresets.builtInPresets().filter { it.id !in existingIds }
        if (missingPresets.isNotEmpty()) {
            personaDao.upsertAll(missingPresets.map { it.copy(isActive = false) })
        }

        val currentAll = personaDao.getAllPersonasSnapshot()
        if (currentAll.none { it.isActive }) {
            val preferredId = securePrefs?.getActivePersonaId() ?: PersonaPresets.PRESET_JARVIS_ID
            val targetId = if (currentAll.any { it.id == preferredId }) preferredId else PersonaPresets.PRESET_JARVIS_ID
            personaDao.activatePersonaTransaction(targetId)
            return@withLock personaDao.getAllPersonasSnapshot()
        }
        return@withLock currentAll
    }

    suspend fun getActivePersonaSafe(): PersonaEntity {
        return try {
            val seeded = ensureSeeded()
            val active = seeded.firstOrNull { it.isActive }
                ?: personaDao.getActivePersona()
                ?: PersonaPresets.DEFAULT_JARVIS
            if (securePrefs != null && securePrefs.getActivePersonaId() != active.id) {
                securePrefs.setActivePersonaId(active.id)
            }
            active
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            PersonaPresets.DEFAULT_JARVIS
        }
    }

    suspend fun selectPersona(id: String): PersonaEntity {
        ensureSeeded()
        val found = personaDao.findById(id)
        val targetId = found?.id ?: PersonaPresets.PRESET_JARVIS_ID
        val activated = personaDao.activatePersonaTransaction(targetId)
        if (!activated) {
            personaDao.activatePersonaTransaction(PersonaPresets.PRESET_JARVIS_ID)
        }
        val active = personaDao.findById(targetId) ?: personaDao.getActivePersona() ?: PersonaPresets.DEFAULT_JARVIS
        securePrefs?.setActivePersonaId(active.id)
        return active
    }

    suspend fun saveOrUpdatePersona(
        id: String? = null,
        name: String,
        roleTitle: String,
        userCallName: String,
        languageStyle: String,
        toneTraits: String,
        systemRules: String,
        voicePitch: Float,
        voiceSpeed: Float,
        activateNow: Boolean = true
    ): Result<PersonaEntity> {
        val cleanName = name.trim()
        if (cleanName.isBlank()) {
            return Result.failure(IllegalArgumentException("Character ka naam likhna zaroori hai."))
        }
        ensureSeeded()

        val existing = id?.let { personaDao.findById(it) }
        val resolvedId = existing?.id ?: "custom_${UUID.randomUUID().toString().take(8)}"
        val resolvedLang = if (languageStyle in PersonaPresets.LANGUAGE_STYLES) languageStyle else "Hinglish"
        val resolvedCallName = userCallName.trim().ifBlank { "Boss" }
        val resolvedRole = roleTitle.trim().ifBlank { "Custom AI Companion" }
        val resolvedTone = toneTraits.trim().ifBlank { "Helpful, natural, expressive" }
        val resolvedRules = systemRules.trim().ifBlank { "Stay helpful, clear, and concise." }
        val clampedPitch = voicePitch.coerceIn(0.6f, 1.5f)
        val clampedSpeed = voiceSpeed.coerceIn(0.6f, 1.5f)

        val entity = PersonaEntity(
            id = resolvedId,
            name = cleanName,
            roleTitle = resolvedRole,
            userCallName = resolvedCallName,
            languageStyle = resolvedLang,
            toneTraits = resolvedTone,
            systemRules = resolvedRules,
            voicePitch = clampedPitch,
            voiceSpeed = clampedSpeed,
            isPreset = existing?.isPreset ?: false,
            isActive = existing?.isActive ?: false,
            updatedAt = System.currentTimeMillis()
        )
        personaDao.upsertPersona(entity)
        return if (activateNow || entity.isActive) {
            Result.success(selectPersona(entity.id))
        } else {
            Result.success(personaDao.findById(entity.id) ?: entity)
        }
    }

    suspend fun updateQuickVoiceAndCallName(
        id: String,
        userCallName: String,
        voicePitch: Float,
        voiceSpeed: Float
    ): PersonaEntity? {
        ensureSeeded()
        val existing = personaDao.findById(id) ?: return null
        val updated = existing.copy(
            userCallName = userCallName.trim().ifBlank { existing.userCallName },
            voicePitch = voicePitch.coerceIn(0.6f, 1.5f),
            voiceSpeed = voiceSpeed.coerceIn(0.6f, 1.5f),
            updatedAt = System.currentTimeMillis()
        )
        personaDao.upsertPersona(updated)
        return updated
    }

    suspend fun deleteCustomPersona(id: String): Result<PersonaEntity> {
        ensureSeeded()
        val target = personaDao.findById(id)
            ?: return Result.failure(IllegalArgumentException("Character nahi mila."))
        if (target.isPreset) {
            return Result.failure(IllegalArgumentException("Built-in preset '${target.name}' delete nahi ho sakta."))
        }
        val wasActive = target.isActive
        personaDao.deleteCustomById(id)
        val nextActive = if (wasActive) {
            selectPersona(PersonaPresets.PRESET_JARVIS_ID)
        } else {
            getActivePersonaSafe()
        }
        return Result.success(nextActive)
    }

    suspend fun resetPresetToDefaults(id: String): PersonaEntity? {
        val defaultPreset = PersonaPresets.findDefaultPresetById(id) ?: return null
        val existing = personaDao.findById(id)
        val restored = defaultPreset.copy(
            isActive = existing?.isActive ?: false,
            updatedAt = System.currentTimeMillis()
        )
        personaDao.upsertPersona(restored)
        return restored
    }
}
