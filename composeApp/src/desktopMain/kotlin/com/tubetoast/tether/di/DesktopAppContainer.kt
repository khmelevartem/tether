package com.tubetoast.tether.di

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import com.tubetoast.tether.config.DefaultDeviceNamePersistence
import com.tubetoast.tether.config.DeviceNamePersistence
import com.tubetoast.tether.discovery.DiscoveredDevicesStore
import com.tubetoast.tether.discovery.MdnsDiscovery
import com.tubetoast.tether.network.FileUploadStorage
import com.tubetoast.tether.network.JvmUploadStorageBackend
import com.tubetoast.tether.network.UploadStorage
import com.tubetoast.tether.preferences.DefaultFileTransferPreferences
import com.tubetoast.tether.preferences.FileTransferPreferences
import com.tubetoast.tether.protocol.DeviceType
import com.tubetoast.tether.transfer.DesktopReceivedFiles
import com.tubetoast.tether.transfer.FilePicker
import com.tubetoast.tether.transfer.ReceivedFiles
import com.tubetoast.tether.transfer.SaveLocationPicker
import com.tubetoast.tether.transfer.WindowHolder
import okio.Path.Companion.toPath
import java.io.File

open class DesktopAppContainer internal constructor(
    config: DesktopAppConfig,
    override val ownDeviceType: DeviceType = DeviceType.Desktop,
    private val platform: DesktopPlatform = desktopPlatform,
) : JvmAppContainer(config) {
    override val dataStore: DataStore<Preferences> = PreferenceDataStoreFactory.createWithPath {
        File(config.preferencesFilePath).also { it.parentFile?.mkdirs() }.absolutePath.toPath()
    }
    override val trustedDataStore: DataStore<Preferences> = PreferenceDataStoreFactory.createWithPath {
        requireNotNull(File(config.preferencesFilePath).parentFile) {
            "preferencesFilePath must have a parent directory: ${config.preferencesFilePath}"
        }.resolve("tether_trusted_devices.preferences_pb")
            .also { it.parentFile?.mkdirs() }
            .absolutePath
            .toPath()
    }
    override val namePersistence: DeviceNamePersistence = config.namePersistenceOverride
        ?: DefaultDeviceNamePersistence(dataStore)
    override val discoveredDevicesStore: DiscoveredDevicesStore = DiscoveredDevicesStore()
    override val mdnsDiscovery: MdnsDiscovery by lazy {
        MdnsDiscovery(platform.mdnsDelegate(discoveredDevicesStore, deviceIdentityStore))
    }
    override val fileTransferPreferences: FileTransferPreferences = DefaultFileTransferPreferences(
        dataStore = dataStore,
        defaultSaveLocation = downloadsDir.absolutePath,
        saveLocationWritable = true,
    )

    internal override fun storageForLocation(path: String): UploadStorage {
        if (path == downloadsDir.absolutePath) return uploadStorage
        val root = path.replace(File.separatorChar, '/')
        val parent = File(path)
            .toPath()
            .parent
            ?.toString()
            ?.replace(File.separatorChar, '/')
        return FileUploadStorage(root, JvmUploadStorageBackend(root), FileUploadStorage.SelectedRoot(parent))
    }

    override val saveLocationPicker: SaveLocationPicker by lazy { platform.saveLocationPicker(windowHolder) }
    open val windowHolder: WindowHolder = WindowHolder()
    internal open val receiptTray by lazy { platform.receiptTray(windowHolder) }
    override val receivedFiles: ReceivedFiles by lazy { DesktopReceivedFiles(platform.fileManagerName) }
    open override val filePicker: FilePicker = platform.guiFilePicker(windowHolder)
}
