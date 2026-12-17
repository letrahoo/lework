import Foundation
import HealthKit

struct HealthMetric: Equatable {
    let key: String
    let type: HKSampleType
    let symbol: String

    // Pure Apple HealthKit SDK identifier -> canonical unit table.
    // Grouping, labels, default selections, and day-boundary rules come from the plugin's
    // `PortalItem.healthArchive` contract rather than being hardcoded in the host.
    // Raw identifiers allow older OS versions to omit unsupported types.
    private static let definitions: [(String, String)] = [
        ("count/min", "RestingHeartRate WalkingHeartRateAverage HeartRateRecoveryOneMinute RespiratoryRate HeartRate CyclingCadence"),
        ("ms", "HeartRateVariabilitySDNN HeartRateVariabilityRMSSD RunningGroundContactTime"),
        ("%", "OxygenSaturation BodyFatPercentage WalkingAsymmetryPercentage WalkingDoubleSupportPercentage AppleWalkingSteadiness PeripheralPerfusionIndex"),
        ("degC", "AppleSleepingWristTemperature BodyTemperature WaterTemperature"),
        ("count", "AppleSleepingBreathingDisturbances BodyMassIndex StepCount FlightsClimbed PushCount SwimmingStrokeCount UVExposure NumberOfTimesFallen"),
        ("mL/(kg*min)", "VO2Max"),
        ("category", "SleepAnalysis MindfulSession HighHeartRateEvent LowHeartRateEvent IrregularHeartRhythmEvent AppleStandHour HandwashingEvent ToothbrushingEvent"),
        ("kg", "BodyMass LeanBodyMass"),
        ("cm", "WaistCircumference Height"),
        ("min", "AppleExerciseTime AppleMoveTime AppleStandTime TimeInDaylight"),
        ("kcal", "ActiveEnergyBurned BasalEnergyBurned DietaryEnergyConsumed"),
        ("m", "DistanceWalkingRunning DistanceCycling DistanceSwimming DistanceWheelchair DistanceDownhillSnowSports DistanceCrossCountrySkiing DistancePaddleSports DistanceRowing DistanceSkatingSports WalkingStepLength SixMinuteWalkTestDistance RunningStrideLength RunningVerticalOscillation UnderwaterDepth"),
        ("s", "Workout"),
        ("m/s", "WalkingSpeed StairAscentSpeed StairDescentSpeed RunningSpeed CyclingSpeed RowingSpeed PaddleSportsSpeed CrossCountrySkiingSpeed"),
        ("W", "RunningPower CyclingPower CyclingFunctionalThresholdPower"),
        ("kcal/(kg*hr)", "PhysicalEffort"),
        ("mL", "DietaryWater"),
        ("g", "DietaryProtein DietaryCarbohydrates DietaryFatTotal DietaryFatSaturated DietaryFatMonounsaturated DietaryFatPolyunsaturated DietaryFiber DietarySugar"),
        ("mg", "DietaryCaffeine DietarySodium DietaryPotassium DietaryCholesterol DietaryCalcium DietaryMagnesium DietaryIron DietaryZinc DietaryVitaminC DietaryVitaminE DietaryChloride DietaryCopper DietaryManganese DietaryNiacin DietaryPantothenicAcid DietaryPhosphorus DietaryThiamin DietaryRiboflavin DietaryVitaminB6"),
        ("mcg", "DietaryVitaminA DietaryVitaminB12 DietaryVitaminD DietaryVitaminK DietaryBiotin DietaryChromium DietaryFolate DietaryIodine DietaryMolybdenum DietarySelenium"),
        ("dBASPL", "EnvironmentalAudioExposure HeadphoneAudioExposure EnvironmentalSoundReduction"),
        ("mmHg", "BloodPressureSystolic BloodPressureDiastolic"),
        ("mg/dL", "BloodGlucose"),
        ("L", "ForcedVitalCapacity ForcedExpiratoryVolume1"),
        ("L/min", "PeakExpiratoryFlowRate"),
    ]

    static let catalog: [HealthMetric] = definitions.flatMap { unit, names in
        names.split(separator: " ").compactMap { name -> HealthMetric? in
            let key = String(name)
            let type: HKSampleType?
            if key == "Workout" {
                type = HKObjectType.workoutType()
            } else if unit == "category" {
                type = HKObjectType.categoryType(forIdentifier: .init(rawValue: "HKCategoryTypeIdentifier" + key))
            } else {
                type = HKObjectType.quantityType(forIdentifier: .init(rawValue: "HKQuantityTypeIdentifier" + key))
            }
            guard let type else { return nil }
            return HealthMetric(key: key, type: type, symbol: unit)
        }
    }

    static let byKey: [String: HealthMetric] = Dictionary(uniqueKeysWithValues: catalog.map { ($0.key, $0) })

    static func resolve(_ keys: [String]) -> [HealthMetric] {
        var seen = Set<String>()
        return keys.compactMap { key in
            guard seen.insert(key).inserted else { return nil }
            return byKey[key]
        }
    }

    var quantityUnit: HKUnit {
        symbol == "mcg" ? HKUnit.gramUnit(with: .micro) : HKUnit(from: symbol)
    }

    func encode(_ sample: HKSample) throws -> ArchiveSample {
        let revision = sample.sourceRevision
        var row = ArchiveSample(
            id: sample.uuid, start: sample.startDate, end: sample.endDate, unit: symbol,
            source: revision.source.bundleIdentifier, version: revision.version,
            product: revision.productType, zone: sample.metadata?[HKMetadataKeyTimeZone] as? String,
            manual: sample.metadata?[HKMetadataKeyWasUserEntered] as? Bool
        )
        if let sample = sample as? HKQuantitySample {
            let unit = quantityUnit
            guard sample.quantity.is(compatibleWith: unit) else { throw ArchiveIssue.unit }
            row.value = sample.quantity.doubleValue(for: unit) * (symbol == "%" ? 100 : 1)
        } else if let sample = sample as? HKCategorySample {
            row.value = Double(sample.value)
        } else if let workout = sample as? HKWorkout {
            row.value = workout.duration
            row.activity = workout.workoutActivityType.rawValue
            if #available(iOS 16, macOS 13, *), let energy = HKObjectType.quantityType(forIdentifier: .activeEnergyBurned) {
                row.kcal = workout.statistics(for: energy)?.sumQuantity()?.doubleValue(for: .kilocalorie())
            } else {
                row.kcal = workout.totalEnergyBurned?.doubleValue(for: .kilocalorie())
            }
            row.meters = workout.totalDistance?.doubleValue(for: .meter())
            if #available(iOS 16, *), let hr = HKObjectType.quantityType(forIdentifier: .heartRate) {
                row.heartRate = workout.statistics(for: hr)?.averageQuantity()?.doubleValue(
                    for: HKUnit.count().unitDivided(by: .minute()))
            }
        } else {
            throw ArchiveIssue.unit
        }
        return row
    }
}

struct ArchiveSample: Encodable {
    let id: UUID
    let start, end: Date
    let unit, source: String
    let version, product, zone: String?
    let manual: Bool?
    var value: Double = 0
    var activity: UInt?
    var kcal, meters, heartRate: Double?
}

struct ArchivePage: Encodable {
    let schema = "lework_healthkit_v2"
    let kind: String
    let samples: [ArchiveSample]
    let deleted: [UUID]
    var count: Int { samples.count + deleted.count }

    func encoded() throws -> Data {
        let encoder = JSONEncoder()
        let iso = Date.ISO8601FormatStyle(includingFractionalSeconds: true)
        encoder.dateEncodingStrategy = .custom { date, encoder in
            var c = encoder.singleValueContainer()
            try c.encode(date.formatted(iso))
        }
        return try encoder.encode(self)
    }
}

enum ArchiveIssue: Error {
    case unit, network, unconfirmed, changed, unavailable
}

struct ArchiveAck: Decodable {
    let ok: Bool
    let schema, kind: String
    let accepted: Int

    func confirms(_ page: ArchivePage) -> Bool {
        ok && schema == page.schema && kind == page.kind && accepted == page.count
    }
}
