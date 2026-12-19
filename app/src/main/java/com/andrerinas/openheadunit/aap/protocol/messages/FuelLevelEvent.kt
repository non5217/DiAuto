package com.andrerinas.openheadunit.aap.protocol.messages

import com.andrerinas.openheadunit.aap.protocol.proto.Sensors

class FuelLevelEvent(percent: Int) : SensorEvent(
    Sensors.SensorType.FUEL_LEVEL_VALUE,
    Sensors.SensorBatch.newBuilder().addFuelData(
        Sensors.SensorBatch.FuelData.newBuilder().setFuellevel(percent)
    ).build()
)
