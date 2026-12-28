package com.example.wiprober.mapper.engine.radio

import com.example.wiprober.engine.radio.BleRadioEngine
import com.example.wiprober.engine.radio.CellularRadioEngine
import com.example.wiprober.engine.radio.WifiRadioEngine

/** Phase-1 source-compatibility aliases pointing to the consolidated M1 radio engines. */
typealias WifiStatusAndSpectrumEngine = WifiRadioEngine
typealias CellularEngine = CellularRadioEngine
typealias BleScannerEngine = BleRadioEngine
