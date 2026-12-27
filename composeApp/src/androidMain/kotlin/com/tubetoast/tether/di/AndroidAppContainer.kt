package com.tubetoast.tether.di

import android.net.Uri
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import com.tubetoast.tether.config.DefaultDeviceNamePersistence
import com.tubetoast.tether.config.DeviceNamePersistence
import com.tubetoast.tether.discovery.DiscoveredDevicesStore
import com.tubetoast.tether.discovery.MdnsDiscovery
import com.tubetoast.tether.network.AndroidMediaStoreUploadStorage
import com.tubetoast.tether.network.AndroidTransferLockHolder
import com.tubetoast.tether.network.AndroidTreeUploadStorage
import com.tubetoast.tether.network.UploadStorage
import com.tubetoast.tether.preferences.DefaultFileTransferPreferences
import com.tubetoast.tether.preferences.FileTransferPreferences
import com.tubetoast.tether.protocol.DeviceType
import com.tubetoast.tether.transfer.AndroidFilePicker
import com.tubetoast.tether.transfer.AndroidPickerCoordinator
import com.tubetoast.tether.transfer.AndroidReceiptNotifications
import com.tubetoast.tether.transfer.AndroidReceivedFiles
import com.tubetoast.tether.transfer.AndroidSaveLocationPicker
import com.tubetoast.tether.transfer.DefaultTransferActivityTracker
import com.tubetoast.tether.transfer.FilePicker
import com.tubetoast.tether.transfer.ReceiptNotification
import com.tubetoast.tether.transfer.ReceivedFiles
import com.tubetoast.tether.transfer.TransferActivityTracker
import kotlinx.coroutines.sync.Mutex
import okio.Path.Companion.toOkioPath

open class AndroidAppContainer(
    config: AndroidAppConfig,
) : JvmAppContainer(config) {
    val application = config.application
    internal val foregroundBackendLock = Mutex()
    private val lockHolder = AndroidTransferLockHolder(application)
    override val transferActivityTracker: TransferActivityTracker by lazy {
        DefaultTransferActivityTracker(
            scope = appScope,
            onFirstEnter = lockHolder::acquire,
            onLastExit = lockHolder::release,
        )
    }
    override val dataStore: DataStore<Preferences> = PreferenceDataStoreFactory.createWithPath {
        application.filesDir
            .resolve("datastore/tether_preferences.preferences_pb")
            .also {
                it.parentFile?.mkdirs()
            }.toOkioPath()
    }
    override val trustedDataStore: DataStore<Preferences> = PreferenceDataStoreFactory.createWithPath {
        application.filesDir
            .resolve("datastore/tether_trusted_devices.preferences_pb")
            .also {
                it.parentFile?.mkdirs()
            }.toOkioPath()
    }
    override val namePersistence: DeviceNamePersistence = DefaultDeviceNamePersistence(dataStore)
    override val discoveredDevicesStore: DiscoveredDevicesStore = DiscoveredDevicesStore()
    override val mdnsDiscovery: MdnsDiscovery by lazy {
        MdnsDiscovery(application, discoveredDevicesStore, deviceIdentityStore)
    }
    override val fileTransferPreferences: FileTransferPreferences = DefaultFileTransferPreferences(
        dataStore = dataStore,
        defaultSaveLocation = AndroidMediaStoreUploadStorage.defaultSaveLocation,
        saveLocationWritable = true,
    )
    override val ownDeviceType: DeviceType = DeviceType.Android

    internal override val uploadStorage: UploadStorage by lazy {
        AndroidMediaStoreUploadStorage(application.contentResolver)
    }

    private val treeLock = Any()

    internal override fun storageForLocation(path: String): UploadStorage = if (path.startsWith("content://")) {
        AndroidTreeUploadStorage(application.contentResolver, Uri.parse(path), treeLock)
    } else {
        uploadStorage
    }

    override val saveLocationPicker = AndroidSaveLocationPicker(application.contentResolver)

    val pickerCoordinator: AndroidPickerCoordinator = AndroidPickerCoordinator()

    val androidFilePicker: AndroidFilePicker = AndroidFilePicker(
        coordinator = pickerCoordinator,
        contentResolver = application.contentResolver,
        appContext = application,
    )

    internal open val postReceipt: (ReceiptNotification) -> Unit = AndroidReceiptNotifications(application)::post
    override val receivedFiles: ReceivedFiles by lazy { AndroidReceivedFiles(application) }
    override val filePicker: FilePicker = androidFilePicker
}
