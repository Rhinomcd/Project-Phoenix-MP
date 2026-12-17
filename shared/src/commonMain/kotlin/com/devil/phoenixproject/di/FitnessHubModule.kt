package com.devil.phoenixproject.di

import com.devil.phoenixproject.data.integration.fitnesshub.FitnessHubClient
import com.devil.phoenixproject.data.integration.fitnesshub.FitnessHubConfigProvider
import com.devil.phoenixproject.data.integration.fitnesshub.FitnessHubSync
import com.devil.phoenixproject.data.integration.fitnesshub.FitnessHubTelemetry
import com.devil.phoenixproject.data.integration.fitnesshub.SqlFitnessHubTelemetry
import org.koin.dsl.module
import org.koin.dsl.onClose

val fitnessHubModule = module {
    single { FitnessHubClient() } onClose { it?.close() }
    single<FitnessHubTelemetry> { SqlFitnessHubTelemetry(get(), get(), get(), get(), get()) }
    single {
        FitnessHubSync(
            config = getOrNull<FitnessHubConfigProvider>()?.config,
            client = get(),
            workoutRepository = get(),
            userProfileRepository = get(),
            settings = get(),
            telemetry = get(),
        )
    }
}
