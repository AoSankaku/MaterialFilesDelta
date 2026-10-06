package me.zhanghai.android.files.settings

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Parcel
import java.io.DataInputStream
import java.io.File
import java.util.UUID
import java8.nio.file.Path
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.RecoveryStore
import me.zhanghai.android.files.app.defaultSharedPreferences
import me.zhanghai.android.files.compat.PreferenceManagerCompat
import me.zhanghai.android.files.filelist.FileSortOptions
import me.zhanghai.android.files.filelist.FileViewType
import me.zhanghai.android.files.navigation.BookmarkDirectory
import me.zhanghai.android.files.navigation.StandardDirectorySettings
import me.zhanghai.android.files.storage.Storage
import me.zhanghai.android.files.util.use
import me.zhanghai.android.files.util.toBase64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class PreferenceRecoveryTest {
    private lateinit var application: Application

    @Before
    fun setUp() {
        application = RuntimeEnvironment.getApplication()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, application)
    }

    @Test
    fun repairsInvalidEnumAndWrongPrimitiveTypeWithoutChangingNeighbor() {
        val suffix = uniqueSuffix()
        val preferences = preferences(suffix)
        val key = application.getString(R.string.pref_key_file_list_view_type)
        preferences.edit().putString(key, "99").putString("neighbor", "keep").commit()
        var removalCount = 0
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, changedKey ->
            if (changedKey == key) ++removalCount
        }
        preferences.registerOnSharedPreferenceChangeListener(listener)

        val setting = EnumSettingLiveData(
            suffix, R.string.pref_key_file_list_view_type, null,
            R.string.pref_default_value_file_list_view_type, FileViewType::class.java
        )

        assertEquals(FileViewType.LIST, setting.value)
        assertFalse(preferences.contains(key))
        assertEquals("keep", preferences.getString("neighbor", null))
        assertEquals(1, removalCount)
        val backup = readOnlyStringBackup(preferencesName(suffix), key)
        assertEquals("99", backup)
        assertTrue(RecoveryStore(application).takeRepairNotice())
        preferences.unregisterOnSharedPreferenceChangeListener(listener)

        val malformedSuffix = uniqueSuffix()
        val malformedPreferences = preferences(malformedSuffix)
        val malformedKey = application.getString(R.string.pref_key_file_list_view_type)
        malformedPreferences.edit().putString(malformedKey, "not-an-ordinal").commit()
        val malformedSetting = EnumSettingLiveData(
            malformedSuffix, R.string.pref_key_file_list_view_type, null,
            R.string.pref_default_value_file_list_view_type, FileViewType::class.java
        )
        assertEquals(FileViewType.LIST, malformedSetting.value)
        assertFalse(malformedPreferences.contains(malformedKey))

        val integerSuffix = uniqueSuffix()
        val integerPreferences = preferences(integerSuffix)
        val integerKey = application.getString(R.string.pref_key_ftp_server_port)
        integerPreferences.edit().putString(integerKey, "raw-value").commit()
        val integerSetting = IntegerSettingLiveData(
            integerSuffix, R.string.pref_key_ftp_server_port, null,
            R.integer.pref_default_value_ftp_server_port
        )
        assertEquals(application.resources.getInteger(R.integer.pref_default_value_ftp_server_port),
            integerSetting.value)
        assertFalse(integerPreferences.contains(integerKey))
        assertEquals("raw-value", readOnlyStringBackup(preferencesName(integerSuffix), integerKey))

        val rawValues = listOf(
            1 to "string-value",
            2 to setOf("first", "second"),
            3 to 123,
            4 to 123L,
            5 to 1.25f,
            6 to true
        )
        rawValues.forEach { (type, rawValue) ->
            val rawSuffix = uniqueSuffix()
            val rawPreferences = preferences(rawSuffix)
            val rawKey = application.getString(R.string.pref_key_ftp_server_username)
            putRawValue(rawPreferences.edit(), rawKey, rawValue).commit()
            assertTrue(
                PreferenceRecovery.repair(
                    application,
                    rawPreferences,
                    preferencesName(rawSuffix),
                    rawKey,
                    IllegalArgumentException("Invalid stored setting")
                )
            )
            assertFalse(rawPreferences.contains(rawKey))
            val backup = readBackup(preferencesName(rawSuffix), rawKey)
            assertEquals(type, backup.type)
            assertEquals(rawValue, backup.value)
        }
    }

    @Test
    fun repairsMalformedParcelWrongOuterTypeAndInvalidListElements() {
        val preferences = defaultPreferences()
        val brokenBase64Key = application.getString(R.string.pref_key_file_list_default_directory)
        val wrongPathTypeKey = application.getString(R.string.pref_key_ftp_server_home_directory)
        val storagesKey = application.getString(R.string.pref_key_storages)
        val sortsKey = application.getString(R.string.pref_key_file_list_sort_options)
        val standardDirectoriesKey = application.getString(
            R.string.pref_key_standard_directory_settings
        )
        val bookmarksKey = application.getString(R.string.pref_key_bookmark_directories)
        val serializedNonPath = parcelValue("not-a-path")
        preferences.edit()
            .putString(brokenBase64Key, "!")
            .putString(wrongPathTypeKey, serializedNonPath)
            .putString(storagesKey, parcelValue(arrayListOf("not-storage")))
            .putString(sortsKey, parcelValue("not-sort-options"))
            .putString(standardDirectoriesKey, parcelValue(arrayListOf("not-settings")))
            .putString(bookmarksKey, parcelValue(arrayListOf("not-bookmark")))
            .putString("healthy-neighbor", "keep")
            .commit()

        assertTrue(Settings.FILE_LIST_DEFAULT_DIRECTORY.value is Path)
        assertTrue(Settings.FTP_SERVER_HOME_DIRECTORY.value is Path)
        assertTrue((Settings.STORAGES.value as List<*>).all { it is Storage })
        assertTrue(Settings.FILE_LIST_SORT_OPTIONS.value is FileSortOptions)
        assertTrue((Settings.STANDARD_DIRECTORY_SETTINGS.value as List<*>).all {
            it is StandardDirectorySettings
        })
        assertTrue((Settings.BOOKMARK_DIRECTORIES.value as List<*>).all {
            it is BookmarkDirectory
        })

        listOf(
            brokenBase64Key,
            wrongPathTypeKey,
            storagesKey,
            sortsKey,
            standardDirectoriesKey,
            bookmarksKey
        ).forEach { key ->
            assertFalse("invalid preference remained: $key", preferences.contains(key))
        }
        assertEquals("keep", preferences.getString("healthy-neighbor", null))
        assertEquals("!", readOnlyStringBackup(preferencesName(null), brokenBase64Key))
        assertEquals(serializedNonPath,
            readOnlyStringBackup(preferencesName(null), wrongPathTypeKey))
    }

    @Test
    fun nullablePathOverrideMayRemainNullAndBadOverrideIsRepaired() {
        val suffix = uniqueSuffix()
        val keySuffix = "nullable-override"
        val preferences = preferences(suffix)
        val key = "${application.getString(R.string.pref_key_file_list_sort_options)}_$keySuffix"
        preferences.edit().putString(key, parcelValue(null)).commit()

        val nullableSetting = ParcelValueSettingLiveData<FileSortOptions?>(
            suffix,
            R.string.pref_key_file_list_sort_options,
            keySuffix,
            null,
            { it == null || isValidSortOptions(it) }
        )
        assertNull(nullableSetting.value)
        assertTrue(preferences.contains(key))

        preferences.edit().putString(key, parcelValue("bad-override")).commit()
        assertNull(nullableSetting.value)
        assertFalse(preferences.contains(key))

        for (malformed in listOf("", "!")) {
            preferences.edit().putString(key, malformed).commit()
            assertNull(nullableSetting.value)
            assertFalse(preferences.contains(key))
        }
    }

    @Test
    fun observerExceptionsFromLiveDataEmissionAreNotSwallowed() {
        val suffix = uniqueSuffix()
        val preferences = preferences(suffix)
        val key = application.getString(R.string.pref_key_ftp_server_port)
        val setting = IntegerSettingLiveData(
            suffix, R.string.pref_key_ftp_server_port, null,
            R.integer.pref_default_value_ftp_server_port
        )
        val observerFailure = IllegalStateException("observer failure")
        var shouldThrow = false
        setting.observeForever { if (shouldThrow) throw observerFailure }
        shouldThrow = true

        val thrown = try {
            preferences.edit().putString(key, "wrong-type").commit()
            null
        } catch (e: IllegalStateException) {
            e
        }
        assertTrue(thrown === observerFailure)
        assertFalse(preferences.contains(key))
    }

    @Test
    fun leavesInvalidKeyWhenPrivateBackupCannotBeWritten() {
        val suffix = uniqueSuffix()
        val preferences = preferences(suffix)
        val key = application.getString(R.string.pref_key_file_list_view_type)
        preferences.edit().putString(key, "not-an-ordinal").commit()
        val backupParentFile = File(application.cacheDir, uniqueSuffix()).apply { writeText("file") }
        val context = object : ContextWrapper(application) {
            override fun getNoBackupFilesDir(): File = backupParentFile
        }

        assertFalse(
            PreferenceRecovery.repair(
                context,
                preferences,
                preferencesName(suffix),
                key,
                IllegalArgumentException("Invalid stored setting")
            )
        )
        assertEquals("not-an-ordinal", preferences.getString(key, null))

        assertTrue(
            PreferenceRecovery.repair(
                context,
                preferences,
                preferencesName(suffix),
                "missing-setting",
                IllegalArgumentException("Invalid stored setting")
            )
        )
    }

    private fun isValidSortOptions(value: Any?): Boolean =
        value is FileSortOptions
            && value.by in FileSortOptions.By.values()
            && value.order in FileSortOptions.Order.values()

    private fun parcelValue(value: Any?): String = Parcel.obtain().use { parcel ->
        parcel.writeValue(value)
        parcel.marshall().toBase64().value
    }

    private fun readOnlyStringBackup(preferencesName: String, key: String): String {
        val backup = readBackup(preferencesName, key)
        assertEquals(1, backup.type)
        return backup.value as String
    }

    private fun readBackup(preferencesName: String, key: String): BackupRecord {
        val backups = java.io.File(application.noBackupFilesDir, "preference-recovery")
            .listFiles()
            .orEmpty()
        val matchingBackup = backups.firstOrNull { file ->
            runCatching {
                DataInputStream(file.inputStream()).use { input ->
                    input.readInt() == 0x4D465052
                        && input.readInt() == 1
                        && input.readString() == preferencesName
                        && input.readString() == key
                }
            }.getOrDefault(false)
        }
        assertNotNull(matchingBackup)
        return DataInputStream(matchingBackup!!.inputStream()).use { input ->
            input.readInt()
            input.readInt()
            input.readString()
            input.readString()
            val type = input.readUnsignedByte()
            val value: Any = when (type) {
                1 -> input.readString()
                2 -> List(input.readInt()) { input.readString() }.toSet()
                3 -> input.readInt()
                4 -> input.readLong()
                5 -> input.readFloat()
                6 -> input.readBoolean()
                else -> error("unexpected preference type")
            }
            BackupRecord(type, value)
        }
    }

    private fun putRawValue(
        editor: SharedPreferences.Editor,
        key: String,
        value: Any
    ): SharedPreferences.Editor = when (value) {
        is String -> editor.putString(key, value)
        is Set<*> -> editor.putStringSet(key, value.filterIsInstance<String>().toSet())
        is Int -> editor.putInt(key, value)
        is Long -> editor.putLong(key, value)
        is Float -> editor.putFloat(key, value)
        is Boolean -> editor.putBoolean(key, value)
        else -> error("unsupported test preference type")
    }

    private fun DataInputStream.readString(): String {
        val size = readInt()
        val bytes = ByteArray(size)
        readFully(bytes)
        return bytes.toString(Charsets.UTF_8)
    }

    private fun uniqueSuffix(): String = "test_${UUID.randomUUID()}"

    private fun preferences(nameSuffix: String): SharedPreferences =
        application.getSharedPreferences("${preferencesName(nameSuffix)}", Context.MODE_PRIVATE)

    private fun defaultPreferences(): SharedPreferences = preferencesCompat()

    private fun preferencesCompat(): SharedPreferences = defaultSharedPreferences

    private fun preferencesName(nameSuffix: String?): String =
        if (nameSuffix == null) {
            PreferenceManagerCompat.getDefaultSharedPreferencesName(application)
        } else {
            "${application.packageName}_preferences_$nameSuffix"
        }

    private data class BackupRecord(val type: Int, val value: Any)
}
