// Copyright 2026 BandLab Singapore Pte Ltd
// SPDX-License-Identifier: Apache-2.0
package com.bandlab.metro.station

import com.bandlab.metro.station.configselector.ContributesConfigSelectorContributionExtension
import com.bandlab.metro.station.configselector.ContributesConfigSelectorFir
import com.bandlab.metro.station.entry.StationEntryContributionExtension
import com.bandlab.metro.station.entry.StationEntryFir
import com.bandlab.metro.station.graph.MetroStationContributionExtension
import com.bandlab.metro.station.graph.MetroStationFir
import dev.zacsweers.metro.compiler.api.MetroCompilerExtension
import dev.zacsweers.metro.compiler.api.MetroExtensionRegistrar

/**
 * Plugs Metro Station's FIR generators and graph contributions into Metro. Loaded by Metro through
 * the `META-INF/services` entry for [MetroCompilerExtension].
 *
 * The generators also provide contribution hints, which Metro collects from
 * [MetroExtensionRegistrar.firDeclarations].
 */
public class MetroStationCompilerExtension : MetroCompilerExtension {
    override fun MetroExtensionRegistrar.register() {
        val compatContext = compatContext
        firDeclarations { session -> StationEntryFir(session, compatContext) }
        firDeclarations { session -> MetroStationFir(session, compatContext) }
        firDeclarations { session -> ContributesConfigSelectorFir(session, compatContext) }

        // When Metro generates classes in IR, the MetroContribution markers don't exist in FIR, so
        // the graph can't reference them as supertypes. Metro finds them through hints instead.
        if (!options.generateClassesInIr) {
            firContributions(::StationEntryContributionExtension)
            firContributions(::MetroStationContributionExtension)
            firContributions(::ContributesConfigSelectorContributionExtension)
        }
    }
}
