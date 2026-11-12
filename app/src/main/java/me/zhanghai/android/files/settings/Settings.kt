/*
 * Copyright (c) 2018 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.settings

import android.os.Environment
import android.text.TextUtils
import java8.nio.file.Path
import java8.nio.file.Paths
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.application
import me.zhanghai.android.files.compat.EnvironmentCompat2
import me.zhanghai.android.files.filelist.FileSortOptions
import me.zhanghai.android.files.filelist.FileViewType
import me.zhanghai.android.files.filelist.OpenApkDefaultAction
import me.zhanghai.android.files.navigation.BookmarkDirectory
import me.zhanghai.android.files.navigation.StandardDirectorySettings
import me.zhanghai.android.files.provider.root.RootStrategy
import me.zhanghai.android.files.storage.FileSystemRoot
import me.zhanghai.android.files.storage.PrimaryStorageVolume
import me.zhanghai.android.files.storage.Storage
import me.zhanghai.android.files.theme.custom.ThemeColor
import me.zhanghai.android.files.theme.night.NightMode
import java.io.File

object Settings {
    val STORAGES: SettingLiveData<List<Storage>> =
        ParcelValueSettingLiveData(
            R.string.pref_key_storages,
            listOf(FileSystemRoot(null, true), PrimaryStorageVolume(null, true)),
            { value -> value is List<*> && value.all { it is Storage } }
        )

    val ROOT_STORAGE_VISIBILITY_OVERRIDDEN: SettingLiveData<Boolean> =
        BooleanSettingLiveData(
            R.string.pref_key_root_storage_visibility_overridden,
            R.bool.pref_default_value_root_storage_visibility_overridden
        )

    val FILE_LIST_DEFAULT_DIRECTORY: SettingLiveData<Path> =
        ParcelValueSettingLiveData(
            R.string.pref_key_file_list_default_directory,
            @Suppress("DEPRECATION")
            Paths.get(Environment.getExternalStorageDirectory().absolutePath),
            { it is Path }
        )

    val FILE_LIST_PERSISTENT_DRAWER_OPEN: SettingLiveData<Boolean> =
        BooleanSettingLiveData(
            R.string.pref_key_file_list_persistent_drawer_open,
            R.bool.pref_default_value_file_list_persistent_drawer_open
        )

    val FILE_LIST_SHOW_HIDDEN_FILES: SettingLiveData<Boolean> =
        BooleanSettingLiveData(
            R.string.pref_key_file_list_show_hidden_files,
            R.bool.pref_default_value_file_list_show_hidden_files
        )

    val FILE_LIST_SELECT_IMAGES_ON_ICON_TAP: SettingLiveData<Boolean> =
        BooleanSettingLiveData(
            R.string.pref_key_file_list_select_images_on_icon_tap,
            R.bool.pref_default_value_file_list_select_images_on_icon_tap
        )

    val FILE_LIST_SELECT_VIDEOS_ON_ICON_TAP: SettingLiveData<Boolean> =
        BooleanSettingLiveData(
            R.string.pref_key_file_list_select_videos_on_icon_tap,
            R.bool.pref_default_value_file_list_select_videos_on_icon_tap
        )

    val FILE_LIST_SELECT_OTHER_FILES_ON_ICON_TAP: SettingLiveData<Boolean> =
        BooleanSettingLiveData(
            R.string.pref_key_file_list_select_other_files_on_icon_tap,
            R.bool.pref_default_value_file_list_select_other_files_on_icon_tap
        )

    val FILE_LIST_SELECT_FOLDERS_ON_ICON_TAP: SettingLiveData<Boolean> =
        BooleanSettingLiveData(
            R.string.pref_key_file_list_select_folders_on_icon_tap,
            R.bool.pref_default_value_file_list_select_folders_on_icon_tap
        )

    val FILE_LIST_VIEW_TYPE: SettingLiveData<FileViewType> =
        EnumSettingLiveData(
            R.string.pref_key_file_list_view_type, R.string.pref_default_value_file_list_view_type,
            FileViewType::class.java
        )

    val FILE_LIST_SORT_OPTIONS: SettingLiveData<FileSortOptions> =
        ParcelValueSettingLiveData(
            R.string.pref_key_file_list_sort_options,
            FileSortOptions(FileSortOptions.By.NAME, FileSortOptions.Order.ASCENDING, true),
            ::isFileSortOptions
        )

    val FILE_LIST_NAME_PRIORITY_SYMBOLS: SettingLiveData<String> =
        StringSettingLiveData(
            R.string.pref_key_file_list_name_priority_symbols, R.string.pref_default_value_empty
        )

    val CREATE_ARCHIVE_TYPE: SettingLiveData<Int> =
        ResourceIdSettingLiveData(R.string.pref_key_create_archive_type, R.id.zipRadio)

    val FTP_SERVER_ANONYMOUS_LOGIN: SettingLiveData<Boolean> =
        BooleanSettingLiveData(
            R.string.pref_key_ftp_server_anonymous_login,
            R.bool.pref_default_value_ftp_server_anonymous_login
        )

    val FTP_SERVER_USERNAME: SettingLiveData<String> =
        StringSettingLiveData(
            R.string.pref_key_ftp_server_username, R.string.pref_default_value_ftp_server_username
        )

    val FTP_SERVER_PASSWORD: SettingLiveData<String> =
        StringSettingLiveData(
            R.string.pref_key_ftp_server_password, R.string.pref_default_value_empty
        )

    val FTP_SERVER_PORT: SettingLiveData<Int> =
        IntegerSettingLiveData(
            R.string.pref_key_ftp_server_port, R.integer.pref_default_value_ftp_server_port
        )

    val FTP_SERVER_HOME_DIRECTORY: SettingLiveData<Path> =
        ParcelValueSettingLiveData(
            R.string.pref_key_ftp_server_home_directory,
            @Suppress("DEPRECATION")
            Paths.get(Environment.getExternalStorageDirectory().absolutePath),
            { it is Path }
        )

    val FTP_SERVER_WRITABLE: SettingLiveData<Boolean> =
        BooleanSettingLiveData(
            R.string.pref_key_ftp_server_writable, R.bool.pref_default_value_ftp_server_writable
        )

    val THEME_COLOR: SettingLiveData<ThemeColor> =
        EnumSettingLiveData(
            R.string.pref_key_theme_color, R.string.pref_default_value_theme_color,
            ThemeColor::class.java
        )

    val MATERIAL_DESIGN_3: SettingLiveData<Boolean> =
        BooleanSettingLiveData(
            R.string.pref_key_material_design_3, R.bool.pref_default_value_material_design_3
        )

    val NIGHT_MODE: SettingLiveData<NightMode> =
        EnumSettingLiveData(
            R.string.pref_key_night_mode, R.string.pref_default_value_night_mode,
            NightMode::class.java
        )

    val BLACK_NIGHT_MODE: SettingLiveData<Boolean> =
        BooleanSettingLiveData(
            R.string.pref_key_black_night_mode, R.bool.pref_default_value_black_night_mode
        )

    val FILE_LIST_ANIMATION: SettingLiveData<Boolean> =
        BooleanSettingLiveData(
            R.string.pref_key_file_list_animation, R.bool.pref_default_value_file_list_animation
        )

    val FILE_LIST_REFRESH_ON_PANE_SWITCH: SettingLiveData<Boolean> =
        BooleanSettingLiveData(
            R.string.pref_key_file_list_refresh_on_pane_switch,
            R.bool.pref_default_value_file_list_refresh_on_pane_switch
        )

    val WEBDAV_DIRECTORY_PARALLELISM: SettingLiveData<Int> =
        IntegerSettingLiveData(
            R.string.pref_key_webdav_directory_parallelism,
            R.integer.pref_default_value_webdav_directory_parallelism
        )

    val FILE_LIST_OPEN_ON_LONG_CLICK_WHILE_SELECTING: SettingLiveData<Boolean> =
        BooleanSettingLiveData(
            R.string.pref_key_file_list_open_on_long_click_while_selecting,
            R.bool.pref_default_value_file_list_open_on_long_click_while_selecting
        )

    val FILE_LIST_USE_STORAGE_NAMES: SettingLiveData<Boolean> =
        BooleanSettingLiveData(
            R.string.pref_key_file_list_use_storage_names,
            R.bool.pref_default_value_file_list_use_storage_names
        )

    val FILE_NAME_ELLIPSIZE: SettingLiveData<TextUtils.TruncateAt> =
        EnumSettingLiveData(
            R.string.pref_key_file_name_ellipsize, R.string.pref_default_value_file_name_ellipsize,
            TextUtils.TruncateAt::class.java
        )

    val STANDARD_DIRECTORY_SETTINGS: SettingLiveData<List<StandardDirectorySettings>> =
        ParcelValueSettingLiveData(
            R.string.pref_key_standard_directory_settings,
            emptyList(),
            { value ->
                value is List<*> && value.all {
                    it is StandardDirectorySettings && it.id.isNotEmpty()
                }
            }
        )

    val BOOKMARK_DIRECTORIES: SettingLiveData<List<BookmarkDirectory>> =
        ParcelValueSettingLiveData(
            R.string.pref_key_bookmark_directories, listOf(
                BookmarkDirectory(
                    application.getString(R.string.settings_bookmark_directory_screenshots),
                    Paths.get(
                        File(
                            @Suppress("DEPRECATION")
                            Environment.getExternalStoragePublicDirectory(
                                Environment.DIRECTORY_PICTURES
                            ), EnvironmentCompat2.DIRECTORY_SCREENSHOTS
                        ).absolutePath
                    )
                )
            ),
            { value ->
                value is List<*> && value.all {
                    it is BookmarkDirectory && it.path is Path
                }
            }
        )

    val ROOT_STRATEGY: SettingLiveData<RootStrategy> =
        EnumSettingLiveData(
            R.string.pref_key_root_strategy, R.string.pref_default_value_root_strategy,
            RootStrategy::class.java
        )

    val ARCHIVE_FILE_NAME_ENCODING: SettingLiveData<String> =
        StringSettingLiveData(
            R.string.pref_key_archive_file_name_encoding,
            R.string.pref_default_value_archive_file_name_encoding
        )

    val OPEN_APK_DEFAULT_ACTION: SettingLiveData<OpenApkDefaultAction> =
        EnumSettingLiveData(
            R.string.pref_key_open_apk_default_action,
            R.string.pref_default_value_open_apk_default_action,
            OpenApkDefaultAction::class.java
        )

    val SHOW_PDF_THUMBNAIL_PRE_28: SettingLiveData<Boolean> = BooleanSettingLiveData(
        R.string.pref_key_show_pdf_thumbnail_pre_28,
        R.bool.pref_default_value_show_pdf_thumbnail_pre_28
    )

    val READ_REMOTE_FILES_FOR_THUMBNAIL: SettingLiveData<Boolean> =
        BooleanSettingLiveData(
            R.string.pref_key_read_remote_files_for_thumbnail,
            R.bool.pref_default_value_read_remote_files_for_thumbnail
        )

    val SHOW_CRYPTOMATOR_THUMBNAIL: SettingLiveData<Boolean> = BooleanSettingLiveData(
        R.string.pref_key_show_cryptomator_thumbnail,
        R.bool.pref_default_value_show_cryptomator_thumbnail
    )

    val MEDIA_VIEWER_INCLUDE_VIDEOS: SettingLiveData<Boolean> = BooleanSettingLiveData(
        R.string.pref_key_media_viewer_include_videos,
        R.bool.pref_default_value_media_viewer_include_videos
    )

    val VIDEO_AUTO_LANDSCAPE: SettingLiveData<Boolean> = BooleanSettingLiveData(
        R.string.pref_key_video_auto_landscape,
        R.bool.pref_default_value_video_auto_landscape
    )

    val EXPAND_ERROR_DETAILS: SettingLiveData<Boolean> = BooleanSettingLiveData(
        R.string.pref_key_expand_error_details,
        R.bool.pref_default_value_expand_error_details
    )

    private fun isFileSortOptions(value: Any?): Boolean =
        value is FileSortOptions
            && value.by in FileSortOptions.By.values()
            && value.order in FileSortOptions.Order.values()
}
