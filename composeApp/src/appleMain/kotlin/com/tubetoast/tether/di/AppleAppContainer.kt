package com.tubetoast.tether.di

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import com.tubetoast.tether.config.DefaultDeviceNamePersistence
import com.tubetoast.tether.config.DeviceNamePersistence
import com.tubetoast.tether.discovery.DiscoveredDevicesStore
import com.tubetoast.tether.discovery.MdnsDiscovery
import com.tubetoast.tether.network.AppleUploadStorageBackend
import com.tubetoast.tether.network.FileServer
import com.tubetoast.tether.network.FileUploadStorage
import com.tubetoast.tether.network.PhotosUploadStorageDecorator
import com.tubetoast.tether.network.UploadStorage
import com.tubetoast.tether.preferences.DefaultFileTransferPreferences
import com.tubetoast.tether.preferences.FileTransferPreferences
import com.tubetoast.tether.protocol.DeviceType
import com.tubetoast.tether.security.DeviceKeyPair
import com.tubetoast.tether.transfer.FilePicker
import com.tubetoast.tether.transfer.IosFilePicker
import com.tubetoast.tether.transfer.IosReceivedFiles
import com.tubetoast.tether.transfer.ReceivedFiles
import com.tubetoast.tether.transfer.SaveLocationPicker
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import kotlinx.coroutines.flow.first
import okio.Path.Companion.toPath
import platform.Foundation.NSApplicationSupportDirectory
import platform.Foundation.NSDocumentDirectory
import platform.Foundation.NSError
import platform.Foundation.NSFileManager
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSUserDomainMask

open class AppleAppContainer(
    private val config: AppleAppConfig,
) : AppContainer() {
    override val dataStore: DataStore<Preferences> = PreferenceDataStoreFactory.createWithPath {
        appSupportDir().toPath() / "tether_preferences.preferences_pb"
    }
    override val trustedDataStore: DataStore<Preferences> = PreferenceDataStoreFactory.createWithPath {
        appSupportDir().toPath() / "tether_trusted_devices.preferences_pb"
    }
    override val namePersistence: DeviceNamePersistence = DefaultDeviceNamePersistence(dataStore)
    override val deviceKeyPair: DeviceKeyPair = config.deviceKeyPair
    override val discoveredDevicesStore: DiscoveredDevicesStore = DiscoveredDevicesStore()
    private val documents by lazy {
        AppleUploadStorageBackend(documentsDir().ifEmpty { error("FileServer: NSDocumentDirectory unavailable") })
    }
    internal open val uploadStorage: UploadStorage by lazy {
        PhotosUploadStorageDecorator(
            delegate = FileUploadStorage(root = documents.rootPath, backend = documents),
            saveToGallery = { fileTransferPreferences.observeSaveToGallery().first() },
            backgroundScope = appScope,
        )
    }
    override val fileServer: FileServer by lazy {
        FileServer(
            configuredPort = 0,
            uploadStorage = uploadStorage,
            trustedDeviceStore = trustedDeviceStore,
            deviceKeyPair = deviceKeyPair,
            tracker = transferActivityTracker,
            registry = peerTransferEngineRegistry,
            deviceIdentityStore = deviceIdentityStore,
            discoveredDevicesStore = discoveredDevicesStore,
        )
    }
    override val mdnsDiscovery: MdnsDiscovery by lazy {
        MdnsDiscovery(discoveredDevicesStore, deviceIdentityStore)
    }
    override val fileTransferPreferences: FileTransferPreferences = DefaultFileTransferPreferences(
        dataStore = dataStore,
        defaultSaveLocation = IosReceivedFiles.FILES_LOCATION_LABEL,
        saveLocationWritable = false,
    )
    override val ownDeviceType: DeviceType = DeviceType.Ios

    val iosViewControllerHolder = IosViewControllerHolder()

    override val saveLocationPicker: SaveLocationPicker? = null
    override val receivedFiles: ReceivedFiles by lazy {
        IosReceivedFiles(documents.rootRealPath, iosViewControllerHolder::topmostPresenter)
    }
    override val filePicker: FilePicker = IosFilePicker(
        viewControllerProvider = iosViewControllerHolder::topmostPresenter,
    )
}

@OptIn(ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)
private fun appSupportDir(): String {
    val paths = NSSearchPathForDirectoriesInDomains(NSApplicationSupportDirectory, NSUserDomainMask, true)
    val dir = paths.firstOrNull() as? String ?: error("NSApplicationSupportDirectory unavailable")
    memScoped {
        val errorPtr = alloc<ObjCObjectVar<NSError?>>()
        val ok = NSFileManager.defaultManager.createDirectoryAtPath(
            dir,
            withIntermediateDirectories = true,
            attributes = null,
            error = errorPtr.ptr,
        )
        if (!ok) {
            val msg = errorPtr.value?.localizedDescription ?: "unknown error"
            println("[Tether] AppSupport dir create failed: $msg")
        }
    }
    return dir
}

@OptIn(ExperimentalForeignApi::class)
private fun documentsDir(): String {
    val paths = NSSearchPathForDirectoriesInDomains(NSDocumentDirectory, NSUserDomainMask, true)
    return paths.firstOrNull() as? String ?: ""
}
