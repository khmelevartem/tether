package com.tubetoast.tether.di

import com.tubetoast.tether.CliTransferOutput
import com.tubetoast.tether.protocol.DeviceType
import com.tubetoast.tether.transfer.FilePicker
import com.tubetoast.tether.transfer.NoOpFilePicker

class CliAppContainer(
    config: DesktopAppConfig,
) : DesktopAppContainer(
        config = config,
        ownDeviceType = DeviceType.Cli,
    ) {
    val transferOutput by lazy {
        CliTransferOutput(discoveredDevicesStore::nameFor, System.out::println) {
            System.out.print(it)
            System.out.flush()
        }
    }

    override val filePicker: FilePicker = NoOpFilePicker
}
