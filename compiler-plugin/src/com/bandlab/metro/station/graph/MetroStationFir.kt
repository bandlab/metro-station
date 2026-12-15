// Copyright 2026 BandLab Singapore Pte Ltd
// SPDX-License-Identifier: Apache-2.0
package com.bandlab.metro.station.graph

import com.bandlab.metro.station.graph.MetroStationIds as Ids
import com.bandlab.metro.station.utils.*
import dev.zacsweers.metro.compiler.MetroOptions
import dev.zacsweers.metro.compiler.api.fir.MetroContributionHintExtension
import dev.zacsweers.metro.compiler.api.fir.MetroContributionHintExtension.ContributionHint
import dev.zacsweers.metro.compiler.api.fir.MetroFirDeclarationGenerationExtension
import dev.zacsweers.metro.compiler.compat.CompatContext
import dev.zacsweers.metro.compiler.fir.MetroFirTypeResolver
import org.jetbrains.kotlin.GeneratedDeclarationKey
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.descriptors.Visibilities
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.declarations.FirResolvePhase
import org.jetbrains.kotlin.fir.declarations.builder.buildRegularClass
import org.jetbrains.kotlin.fir.declarations.getAnnotationByClassId
import org.jetbrains.kotlin.fir.declarations.impl.FirResolvedDeclarationStatusImpl
import org.jetbrains.kotlin.fir.declarations.origin
import org.jetbrains.kotlin.fir.expressions.*
import org.jetbrains.kotlin.fir.expressions.builder.buildAnnotationArgumentMapping
import org.jetbrains.kotlin.fir.expressions.builder.buildArgumentList
import org.jetbrains.kotlin.fir.expressions.builder.buildCollectionLiteral
import org.jetbrains.kotlin.fir.extensions.FirDeclarationPredicateRegistrar
import org.jetbrains.kotlin.fir.extensions.MemberGenerationContext
import org.jetbrains.kotlin.fir.extensions.NestedClassGenerationContext
import org.jetbrains.kotlin.fir.extensions.predicateBasedProvider
import org.jetbrains.kotlin.fir.moduleData
import org.jetbrains.kotlin.fir.plugin.createMemberProperty
import org.jetbrains.kotlin.fir.resolve.defaultType
import org.jetbrains.kotlin.fir.resolve.providers.symbolProvider
import org.jetbrains.kotlin.fir.scopes.kotlinScopeProvider
import org.jetbrains.kotlin.fir.symbols.impl.FirClassLikeSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirClassSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirNamedFunctionSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirPropertySymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirRegularClassSymbol
import org.jetbrains.kotlin.fir.toEffectiveVisibility
import org.jetbrains.kotlin.fir.types.*
import org.jetbrains.kotlin.fir.types.builder.buildResolvedTypeRef
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.name.StandardClassIds

/**
 * This FIR declaration generator generates a dependency graph for the feature that is annotated
 * with [Ids.metroStation].
 */
public class MetroStationFir(session: FirSession, compatContext: CompatContext) :
    MetroFirDeclarationGenerationExtension(session),
    MetroContributionHintExtension,
    CompatContext by compatContext {

    /**
     * Represents the resolved component type of an annotated class, determined by its super type.
     */
    private sealed interface ComponentType {
        data class Page(
            val superTypeRef: FirTypeRef,
            val hasParam: Boolean,
        ) : ComponentType

        data class Activity(val superTypeRef: FirTypeRef) : ComponentType

        data object Others : ComponentType
    }

    /**
     * Cache of symbol to its resolved [ComponentType]. Populated in [generateFeatureGraph] (the
     * earliest call site) and reused in [generateFactory] and [generateFeatureServiceProvider].
     */
    private val componentTypeCache = mutableMapOf<ClassId, ComponentType>()

    private val typeResolverFactory by lazy { MetroFirTypeResolver.Factory(session) }

    private val annotatedClasses by lazy {
        session.predicateBasedProvider
            .getSymbolsByPredicate(Ids.metroStationPredicate)
            .filterIsInstance<FirRegularClassSymbol>()
            .toList()
    }

    override fun FirDeclarationPredicateRegistrar.registerPredicates() {
        register(Ids.metroStationPredicate)
    }

    override fun getNestedClassifiersNames(
        classSymbol: FirClassSymbol<*>,
        context: NestedClassGenerationContext,
    ): Set<Name> {
        return when {
            classSymbol in annotatedClasses -> setOf(Ids.graphName, Ids.featureServiceProviderName)
            classSymbol.origin == Key.origin &&
                classSymbol.classId.shortClassName == Ids.graphName -> setOf(Ids.nestedFactoryName)

            else -> emptySet()
        }
    }

    override fun generateNestedClassLikeDeclaration(
        owner: FirClassSymbol<*>,
        name: Name,
        context: NestedClassGenerationContext,
    ): FirClassLikeSymbol<*>? {
        // Generate FeatureGraph inside the annotated class
        if (name == Ids.graphName && owner in annotatedClasses) {
            return generateFeatureGraph(owner)
        }
        // Generate Factory inside FeatureGraph
        if (
            name == Ids.nestedFactoryName &&
                owner.origin == Key.origin &&
                owner.classId.shortClassName == Ids.graphName
        ) {
            return generateFactory(owner)
        }
        // Generate FeatureServiceProvider inside the annotated class
        if (name == Ids.featureServiceProviderName && owner in annotatedClasses) {
            return generateFeatureServiceProvider(owner)
        }
        return null
    }

    override fun getCallableNamesForClass(
        classSymbol: FirClassSymbol<*>,
        context: MemberGenerationContext,
    ): Set<Name> {
        // Generate injectViewModel()/inject() overrides on the annotated class itself
        if (classSymbol in annotatedClasses) {
            return when (resolveComponentType(classSymbol)) {
                is ComponentType.Page -> setOf(Ids.injectViewModelName)
                is ComponentType.Activity -> setOf(Ids.injectName)
                ComponentType.Others -> emptySet()
            }
        }
        if (classSymbol.origin != Key.origin) return emptySet()
        if (classSymbol.isFeatureGraph()) {
            return setOf(
                Ids.bindBaseTypeName,
                Ids.provideParamName,
                Ids.provideParamFlowName,
                Ids.viewModelName,
                Ids.injectName,
            )
        }
        if (classSymbol.isFeatureGraphFactory()) {
            return setOf(Ids.createName)
        }
        return emptySet()
    }

    private fun FirClassSymbol<*>.isFeatureGraph(): Boolean =
        origin == Key.origin && classId.shortClassName == Ids.graphName

    private fun FirClassSymbol<*>.isFeatureGraphFactory(): Boolean =
        origin == Key.origin &&
            classId.shortClassName == Ids.nestedFactoryName &&
            classId.outerClassId?.shortClassName == Ids.graphName

    /** Returns the `@MetroStation`-annotated class that encloses the generated [FeatureGraph]. */
    private fun annotatedSymbolOfGraph(graphClassId: ClassId): FirRegularClassSymbol? {
        val annotatedClassId = graphClassId.outerClassId ?: return null
        return session.symbolProvider.getClassLikeSymbolByClassId(annotatedClassId)
            as? FirRegularClassSymbol
    }

    override fun generateFunctions(
        callableId: CallableId,
        context: MemberGenerationContext?,
    ): List<FirNamedFunctionSymbol> {
        val owner = context?.owner ?: return emptyList()

        // Generate injectViewModel()/inject() overrides on the annotated class
        if (owner in annotatedClasses) {
            return when (callableId.callableName) {
                Ids.injectViewModelName -> listOfNotNull(generateInjectViewModelFunction(owner))
                Ids.injectName -> listOfNotNull(generateInjectFunction(owner))
                else -> emptyList()
            }
        }

        if (owner.origin != Key.origin) return emptyList()

        if (owner.isFeatureGraphFactory()) {
            return when (callableId.callableName) {
                // Generate "create" function for FeatureGraph.Factory
                Ids.createName -> listOfNotNull(generateCreateFunction(owner))
                else -> emptyList()
            }
        }

        if (!owner.isFeatureGraph()) return emptyList()

        val function =
            when (callableId.callableName) {
                // Generate "bindBaseType" function for FeatureGraph
                Ids.bindBaseTypeName -> generateBindBaseTypeFunction(owner)
                // Generate "provideParam" function for FeatureGraph (CommonActivity only)
                Ids.provideParamName -> generateProvideParamFunction(owner)
                // Generate "provideParamFlow" function for FeatureGraph (ParamPage only)
                Ids.provideParamFlowName -> generateProvideParamFlowFunction(owner)
                // Generate "inject(target)" member injector function (non-page only)
                Ids.injectName -> generateInjectorFunction(owner)
                else -> null
            }
        return listOfNotNull(function)
    }

    override fun generateProperties(
        callableId: CallableId,
        context: MemberGenerationContext?,
    ): List<FirPropertySymbol> {
        val owner = context?.owner ?: return emptyList()
        if (!owner.isFeatureGraph()) return emptyList()
        return when (callableId.callableName) {
            // Generate "viewModel" accessor for page FeatureGraph
            Ids.viewModelName -> listOfNotNull(generateViewModelAccessor(owner))
            else -> emptyList()
        }
    }

    private fun generateFeatureGraph(owner: FirClassSymbol<*>): FirClassLikeSymbol<*> {
        val nestedClassId = owner.classId.createNestedClassId(Ids.graphName)
        val classSymbol = FirRegularClassSymbol(nestedClassId)
        val annotation =
            owner.getAnnotationByClassId(Ids.metroStation, session) as? FirAnnotationCall

        val componentType = resolveComponentType(owner)
        val componentScope =
            when (componentType) {
                is ComponentType.Page -> Ids.pageScope
                is ComponentType.Activity -> Ids.activityScope
                ComponentType.Others -> null
            }

        val featureGraph = buildRegularClass {
            resolvePhase = FirResolvePhase.BODY_RESOLVE
            moduleData = session.moduleData
            origin = Key.origin
            source = owner.source
            classKind = ClassKind.INTERFACE
            scopeProvider = session.kotlinScopeProvider
            this.name = nestedClassId.shortClassName
            symbol = classSymbol
            status =
                FirResolvedDeclarationStatusImpl(
                    Visibilities.Public,
                    Modality.ABSTRACT,
                    Visibilities.Public.toEffectiveVisibility(owner, forClass = true),
                )

            if (componentScope != null) {
                annotations += buildSimpleAnnotation(componentScope)
            }

            // The graph exposes its roots through generated members (a `viewModel` accessor for
            // pages, an `inject(target)` function otherwise), so it has no supertypes of its own.
            superTypeRefs += buildResolvedTypeRef {
                coneType = StandardClassIds.Any.constructClassLikeType()
            }

            // Metro's FIR cannot see generated providers inside the graph, so we'll need to
            // annotate the graph
            // with @IROnlyFactoties to generate factories in IR.
            annotations += buildSimpleAnnotation(ClassIds.irOnlyFactories)

            // @DependencyGraph annotation
            annotations +=
                buildSimpleAnnotation(
                    classId = ClassIds.dependencyGraph,
                    argumentMapping =
                        buildAnnotationArgumentMapping {
                            val graphMarkerExpr =
                                annotation?.findArgument(Ids.graphMarkerName)?.let {
                                    resolveClassArgument(it, owner)
                                }

                            mapping[ClassIds.scopeName] = graphMarkerExpr ?: owner.getClassCall()

                            // Propagate additionalScopes from @MetroStation
                            resolveClassArrayArguments(annotation, owner, Ids.additionalScopesName)
                                .takeIf { it.isNotEmpty() }
                                ?.let {
                                    mapping[ClassIds.additionalScopesName] =
                                        buildKClassArrayLiteral(it)
                                }

                            // Propagate excludes from @MetroStation
                            resolveClassArrayArguments(annotation, owner, Ids.excludesName)
                                .takeIf { it.isNotEmpty() }
                                ?.let {
                                    mapping[ClassIds.excludesName] = buildKClassArrayLiteral(it)
                                }

                            mapping[ClassIds.bindingContainersName] =
                                buildKClassArrayLiteral(
                                    buildList {
                                        val defaultDependenciesIds =
                                            when (componentType) {
                                                is ComponentType.Page ->
                                                    setOf(Ids.defaultPageDependencies)
                                                is ComponentType.Activity ->
                                                    setOf(Ids.defaultActivityDeps)

                                                ComponentType.Others -> emptySet()
                                            }

                                        defaultDependenciesIds.forEach { dependenciesId ->
                                            session.symbolProvider
                                                .getClassLikeSymbolByClassId(dependenciesId)
                                                ?.let {
                                                    add(it.getClassCall())
                                                }
                                        }

                                        // Propagate bindingContainers from @MetroStation
                                        addAll(
                                            resolveClassArrayArguments(
                                                annotation,
                                                owner,
                                                Ids.bindingContainersName,
                                            ),
                                        )
                                    },
                                )
                        },
                )
        }
        return featureGraph.symbol
    }

    /**
     * Resolves each `X::class` element of the named array argument [name] on the given [annotation]
     * into a fully-resolved `X::class` expression backed by the resolved class symbol. Unresolved
     * source expressions (e.g. at early FIR phases) are turned into resolved GetClassCalls so that
     * Metro's aggregator can read them.
     */
    private fun resolveClassArrayArguments(
        annotation: FirAnnotationCall?,
        owner: FirClassSymbol<*>,
        name: Name,
    ): List<FirExpression> {
        val elements = annotation?.arrayArgumentElements(name) ?: return emptyList()
        return elements.map { resolveClassArgument(it, owner) }
    }

    /**
     * Resolves a single `X::class` expression into a fully-resolved `X::class` expression backed by
     * the resolved class symbol. Returns [expression] unchanged if it cannot be resolved.
     */
    private fun resolveClassArgument(
        expression: FirExpression,
        owner: FirClassSymbol<*>,
    ): FirExpression {
        val getClassCall = expression as? FirGetClassCall ?: return expression
        val classId =
            when (val argument = getClassCall.argument) {
                is FirResolvedQualifier -> argument.classId
                else -> argument.extractClassId(owner.classId, session)
            } ?: return expression
        return session.symbolProvider.getClassLikeSymbolByClassId(classId)?.getClassCall()
            ?: expression
    }

    private fun buildKClassArrayLiteral(elements: List<FirExpression>) = buildCollectionLiteral {
        val elementType =
            StandardClassIds.KClass.constructClassLikeType(arrayOf(ConeStarProjection))
        coneTypeOrNull = StandardClassIds.Array.constructClassLikeType(arrayOf(elementType))
        argumentList = buildArgumentList { elements.forEach { arguments += it } }
    }

    /**
     * Generates `@Binds fun Feature.bindBaseType(): Page<*>` (or `CommonActivity<*>`), so the base
     * type is available to the default dependencies without generating a provider factory.
     */
    private fun generateBindBaseTypeFunction(owner: FirClassSymbol<*>): FirNamedFunctionSymbol? {
        val annotatedSymbol = annotatedSymbolOfGraph(owner.classId) ?: return null

        val componentType = resolveComponentType(annotatedSymbol)
        val baseType =
            when (componentType) {
                is ComponentType.Page ->
                    Ids.page.constructClassLikeType(arrayOf(ConeStarProjection))
                is ComponentType.Activity ->
                    Ids.commonActivity.constructClassLikeType(arrayOf(ConeStarProjection))
                ComponentType.Others -> return null
            }

        val bindBaseTypeFunction =
            createMemberFunction(
                owner,
                Key,
                Ids.bindBaseTypeName,
                baseType,
            ) {
                extensionReceiverType(annotatedSymbol.defaultType())
            }
        bindBaseTypeFunction.markAbstract(owner)
        bindBaseTypeFunction.replaceAnnotations(listOf(buildSimpleAnnotation(ClassIds.binds)))
        return bindBaseTypeFunction.symbol as FirNamedFunctionSymbol
    }

    /**
     * Generates the abstract `create` function of `FeatureGraph.Factory`. It only declares the
     * inputs the feature actually has:
     * ```
     * fun create(
     *   @Provides feature: Feature,
     *   @Provides param: Param, // ParamPage only
     *   @Includes pageGraphDependencies: AndroidPageGraphDependencies, // Page only
     *   @Includes serviceProvider: FeatureServiceProvider,
     *   @Includes extraDependencies: ExtraDependencies, // Page with extraDependencies only
     * ): FeatureGraph
     * ```
     */
    private fun generateCreateFunction(owner: FirClassSymbol<*>): FirNamedFunctionSymbol? {
        val graphClassId = owner.classId.outerClassId ?: return null
        val annotatedSymbol = annotatedSymbolOfGraph(graphClassId) ?: return null
        val componentType = resolveComponentType(annotatedSymbol)

        val paramType =
            if (componentType is ComponentType.Page && componentType.hasParam) {
                componentType.superTypeRef.unwrapType(1) as? ConeKotlinType ?: return null
            } else {
                null
            }
        val extraDependenciesType =
            if (componentType is ComponentType.Page) {
                annotatedSymbol.resolveExtraDependencies()
            } else {
                null
            }
        val serviceProviderType =
            annotatedSymbol.classId
                .createNestedClassId(Ids.featureServiceProviderName)
                .constructClassLikeType()

        val createFunction =
            createMemberFunction(
                owner,
                Key,
                Ids.createName,
                graphClassId.constructClassLikeType(),
            ) {
                valueParameter(Ids.featureName, annotatedSymbol.defaultType(), key = Key)
                if (paramType != null) {
                    valueParameter(Ids.paramName, paramType, key = Key)
                }
                if (componentType is ComponentType.Page) {
                    valueParameter(
                        Ids.pageGraphDependenciesName,
                        Ids.androidPageGraphDependencies.constructClassLikeType(),
                        key = Key,
                    )
                }
                valueParameter(Ids.serviceProviderName, serviceProviderType, key = Key)
                if (extraDependenciesType != null) {
                    valueParameter(Ids.extraDependenciesName, extraDependenciesType, key = Key)
                }
            }
        createFunction.markAbstract(owner)

        // Instances are bound with @Provides, dependency holders are included with @Includes.
        createFunction.valueParameters.forEach { parameter ->
            val annotationId =
                when (parameter.name) {
                    Ids.featureName,
                    Ids.paramName -> ClassIds.provides
                    else -> ClassIds.includes
                }
            parameter.replaceAnnotations(listOf(buildSimpleAnnotation(annotationId)))
        }

        return createFunction.symbol as FirNamedFunctionSymbol
    }

    /** Generates the `val viewModel: VM` accessor on a page's FeatureGraph. */
    private fun generateViewModelAccessor(owner: FirClassSymbol<*>): FirPropertySymbol? {
        val annotatedSymbol = annotatedSymbolOfGraph(owner.classId) ?: return null
        val componentType = resolveComponentType(annotatedSymbol)
        if (componentType !is ComponentType.Page) return null

        val viewModelType =
            resolvePageViewModelType(componentType.superTypeRef, annotatedSymbol, session)
                as? ConeKotlinType ?: return null

        return createMemberProperty(
                owner,
                Key,
                Ids.viewModelName,
                viewModelType,
                isVal = true,
                hasBackingField = false,
            ) {
                modality = Modality.ABSTRACT
            }
            .symbol
    }

    /**
     * Generates the `fun inject(target: Feature)` member injector function on the FeatureGraph of
     * activities and other classes.
     */
    private fun generateInjectorFunction(owner: FirClassSymbol<*>): FirNamedFunctionSymbol? {
        val annotatedSymbol = annotatedSymbolOfGraph(owner.classId) ?: return null
        if (resolveComponentType(annotatedSymbol) is ComponentType.Page) return null

        val injectFunction =
            createMemberFunction(
                owner,
                Key,
                Ids.injectName,
                session.builtinTypes.unitType.coneType,
            ) {
                valueParameter(Ids.targetName, annotatedSymbol.defaultType(), key = Key)
            }
        injectFunction.markAbstract(owner)
        return injectFunction.symbol as FirNamedFunctionSymbol
    }

    private fun generateProvideParamFunction(owner: FirClassSymbol<*>): FirNamedFunctionSymbol? {
        val annotatedClassId = owner.classId.outerClassId ?: return null
        val annotatedSymbol =
            session.symbolProvider.getClassLikeSymbolByClassId(annotatedClassId)
                as? FirRegularClassSymbol ?: return null

        return when (val componentType = resolveComponentType(annotatedSymbol)) {
            is ComponentType.Page,
            ComponentType.Others -> null
            is ComponentType.Activity -> {
                val typeArg = componentType.superTypeRef.unwrapType(0) ?: return null
                val paramType = typeArg as? ConeKotlinType ?: return null
                if (paramType.classId == StandardClassIds.Unit) return null

                val provideParamFunction =
                    createMemberFunction(owner, Key, Ids.provideParamName, paramType) {
                        valueParameter(Ids.featureName, annotatedSymbol.defaultType(), key = Key)
                    }
                provideParamFunction.replaceAnnotations(
                    listOf(buildSimpleAnnotation(ClassIds.provides)),
                )
                provideParamFunction.symbol as FirNamedFunctionSymbol
            }
        }
    }

    private fun generateProvideParamFlowFunction(
        owner: FirClassSymbol<*>,
    ): FirNamedFunctionSymbol? {
        val annotatedClassId = owner.classId.outerClassId ?: return null
        val annotatedSymbol =
            session.symbolProvider.getClassLikeSymbolByClassId(annotatedClassId)
                as? FirRegularClassSymbol ?: return null

        val paramPageSuperType =
            annotatedSymbol.resolvedSuperTypes.find { it.classId == Ids.paramPage } ?: return null

        val paramTypeArg = paramPageSuperType.typeArguments.getOrNull(1) ?: return null
        val paramType = paramTypeArg as? ConeKotlinType ?: return null

        val flowOfParamType = Ids.coroutinesFlow.constructClassLikeType(arrayOf(paramType))
        val pageParamFlowProviderType = Ids.pageParamFlowProvider.constructClassLikeType()

        val provideParamFlowFunction =
            createMemberFunction(owner, Key, Ids.provideParamFlowName, flowOfParamType) {
                valueParameter("provider".asName(), pageParamFlowProviderType, key = Key)
                valueParameter(Ids.featureName, annotatedSymbol.defaultType(), key = Key)
                valueParameter(Ids.initialParamName, paramType, key = Key)
            }
        provideParamFlowFunction.replaceAnnotations(
            listOf(buildSimpleAnnotation(ClassIds.provides)),
        )
        return provideParamFlowFunction.symbol as FirNamedFunctionSymbol
    }

    /**
     * Generates an `override fun injectViewModel(deps[, initialParam])` on the annotated page
     * class, returning the page's ViewModel type. The second `initialParam` parameter is only
     * generated for a [ParamPage][Ids.paramPage]. The body is filled in IR.
     *
     * The overridden Page/ParamPage `injectViewModel` is a `@GeneratedByMetroStation` (opt-in)
     * member, so the marker is propagated onto the generated override to satisfy the opt-in
     * requirement.
     */
    private fun generateInjectViewModelFunction(owner: FirClassSymbol<*>): FirNamedFunctionSymbol? {
        val componentType = resolveComponentType(owner)
        if (componentType !is ComponentType.Page) return null

        val viewModelType =
            resolvePageViewModelType(componentType.superTypeRef, owner, session) as? ConeKotlinType
                ?: return null
        val pageGraphDepsType = Ids.pageGraphDependencies.constructClassLikeType()
        val paramType =
            if (componentType.hasParam) {
                componentType.superTypeRef.unwrapType(1) as? ConeKotlinType ?: return null
            } else {
                null
            }

        val injectViewModelFunction =
            createMemberFunction(
                owner,
                Key,
                Ids.injectViewModelName,
                viewModelType,
            ) {
                status {
                    isOverride = true
                }
                valueParameter(Ids.depsName, pageGraphDepsType, key = Key)
                if (paramType != null) {
                    valueParameter(Ids.initialParamName, paramType, key = Key)
                }
            }
        injectViewModelFunction.replaceAnnotations(
            listOf(buildSimpleAnnotation(Ids.generatedByMetroStation)),
        )
        return injectViewModelFunction.symbol as FirNamedFunctionSymbol
    }

    /**
     * Generates an `override fun inject()` on the annotated activity class. The body is filled in
     * IR.
     *
     * The overridden [Ids.commonActivity] `inject()` is a `@GeneratedByMetroStation` (opt-in)
     * member, so the marker is propagated onto the generated override to satisfy the opt-in
     * requirement.
     */
    private fun generateInjectFunction(owner: FirClassSymbol<*>): FirNamedFunctionSymbol {
        val injectFunction =
            createMemberFunction(
                owner,
                Key,
                Ids.injectName,
                session.builtinTypes.unitType.coneType,
            ) {
                status {
                    isOverride = true
                }
            }
        injectFunction.replaceAnnotations(
            listOf(buildSimpleAnnotation(Ids.generatedByMetroStation)),
        )
        return injectFunction.symbol as FirNamedFunctionSymbol
    }

    private fun generateFactory(featureGraphOwner: FirClassSymbol<*>): FirClassLikeSymbol<*> {
        val factoryClassId = featureGraphOwner.classId.createNestedClassId(Ids.nestedFactoryName)
        val factorySymbol = FirRegularClassSymbol(factoryClassId)

        val factory = buildRegularClass {
            resolvePhase = FirResolvePhase.BODY_RESOLVE
            moduleData = session.moduleData
            origin = Key.origin
            source = featureGraphOwner.source
            classKind = ClassKind.INTERFACE
            scopeProvider = session.kotlinScopeProvider
            this.name = factoryClassId.shortClassName
            symbol = factorySymbol
            status =
                FirResolvedDeclarationStatusImpl(
                    Visibilities.Public,
                    Modality.ABSTRACT,
                    Visibilities.Public.toEffectiveVisibility(featureGraphOwner, forClass = true),
                )
            annotations += buildSimpleAnnotation(ClassIds.dependencyGraphFactory)

            // The `create` function is generated per feature in [generateCreateFunction].
            superTypeRefs += buildResolvedTypeRef {
                coneType = StandardClassIds.Any.constructClassLikeType()
            }
        }
        return factory.symbol
    }

    /**
     * Resolves the extraDependencies type from the @MetroStation annotation. Returns null if
     * extraDependencies is not declared (defaults to Nothing::class).
     */
    private fun FirClassSymbol<*>.resolveExtraDependencies(): ConeKotlinType? {
        val annotation = getAnnotationByClassId(Ids.metroStation, session) ?: return null

        val rawExpr =
            annotation.argumentMapping.mapping[Ids.extraDependenciesName]
                ?: (annotation as? FirAnnotationCall)?.findArgument(Ids.extraDependenciesName)
                ?: return null

        val expr = if (rawExpr is FirNamedArgumentExpression) rawExpr.expression else rawExpr

        val getClassCall = expr as? FirGetClassCall ?: return null

        val classId =
            when (val argument = getClassCall.argument) {
                is FirResolvedQualifier -> argument.classId
                else -> argument.extractClassId(this.classId, session)
            } ?: return null

        return if (classId == StandardClassIds.Nothing) null else classId.constructClassLikeType()
    }

    private fun generateFeatureServiceProvider(owner: FirClassSymbol<*>): FirClassLikeSymbol<*> {
        val nestedClassId = owner.classId.createNestedClassId(Ids.featureServiceProviderName)
        val classSymbol = FirRegularClassSymbol(nestedClassId)

        val componentType = resolveComponentType(owner)
        val appScopeSymbol = session.symbolProvider.getClassLikeSymbolByClassId(ClassIds.appScope)!!

        val featureServiceProvider = buildRegularClass {
            resolvePhase = FirResolvePhase.BODY_RESOLVE
            moduleData = session.moduleData
            origin = Key.origin
            source = owner.source
            classKind = ClassKind.INTERFACE
            scopeProvider = session.kotlinScopeProvider
            this.name = nestedClassId.shortClassName
            symbol = classSymbol
            status =
                FirResolvedDeclarationStatusImpl(
                    Visibilities.Public,
                    Modality.ABSTRACT,
                    Visibilities.Public.toEffectiveVisibility(owner, forClass = true),
                )

            superTypeRefs += buildResolvedTypeRef { coneType = owner.requireAppDependencies() }

            if (componentType is ComponentType.Activity) {
                superTypeRefs += buildResolvedTypeRef {
                    coneType = Ids.commonActivityServiceProvider.constructClassLikeType()
                }
            }

            // Add DefaultScreenServiceProvider for screens
            if (componentType is ComponentType.Page || componentType is ComponentType.Activity) {
                superTypeRefs += buildResolvedTypeRef {
                    coneType = Ids.defaultScreenServiceProvider.constructClassLikeType()
                }
            }

            // @ContributesTo(AppScope::class)
            annotations +=
                buildSimpleAnnotation(
                    classId = ClassIds.contributesTo,
                    argumentMapping =
                        buildAnnotationArgumentMapping {
                            mapping[ClassIds.scopeName] = appScopeSymbol.getClassCall()
                        },
                )
        }
        return featureServiceProvider.symbol
    }

    private fun resolveComponentType(owner: FirClassSymbol<*>): ComponentType {
        return componentTypeCache.getOrPut(owner.classId) {
            with(typeResolverFactory.create(owner)!!) {
                owner.deepResolveSuperType(Ids.paramPage, session)?.let {
                    return@getOrPut ComponentType.Page(it, hasParam = true)
                }

                owner.deepResolveSuperType(Ids.page, session)?.let {
                    return@getOrPut ComponentType.Page(it, hasParam = false)
                }

                owner.deepResolveSuperType(Ids.commonActivity, session)?.let {
                    return@getOrPut ComponentType.Activity(it)
                }
            }
            ComponentType.Others
        }
    }

    /**
     * Validates that the annotated class has the required @MetroStation annotation and retrieves
     * the appDependencies type from it.
     */
    private fun FirClassSymbol<*>.requireAppDependencies(): ConeKotlinType {
        val annotation =
            getAnnotationByClassId(Ids.metroStation, session)
                ?: error("Cannot find @MetroStation annotation")

        // Try resolved argument mapping first, then fall back to argument list
        val rawExpr =
            annotation.argumentMapping.mapping[Ids.appDependenciesName]
                ?: (annotation as? FirAnnotationCall)?.findArgument(Ids.appDependenciesName)
                ?: error("Cannot find @MetroStation.appDependencies argument")

        // Unwrap FirNamedArgumentExpression if present
        val expr = if (rawExpr is FirNamedArgumentExpression) rawExpr.expression else rawExpr

        // Extract the type from the GetClassCall
        val getClassCall =
            expr as? FirGetClassCall
                ?: error(
                    "Expected a GetClassCall for appDependencies argument, got: ${expr::class.simpleName}",
                )

        return when (val argument = getClassCall.argument) {
            is FirResolvedQualifier -> {
                val classId = argument.classId ?: error("FirResolvedQualifier has no classId")
                classId.constructClassLikeType()
            }

            else -> {
                // At early FIR stages, the argument may not be fully resolved.
                // Extract the ClassId by collecting name parts from the property access chain.
                val classId =
                    argument.extractClassId(this.classId, session)
                        ?: error(
                            "Cannot extract ClassId from GetClassCall argument: ${argument::class.simpleName}",
                        )
                classId.constructClassLikeType()
            }
        }
    }

    override fun getContributionTargets(): List<ContributionTarget> {
        return annotatedClasses.map { classSymbol ->
            val serviceProvider =
                classSymbol.classId.createNestedClassId(Ids.featureServiceProviderName)
            ContributionTarget(contributingClassId = serviceProvider, scope = ClassIds.appScope)
        }
    }

    override fun getContributionHints(): List<ContributionHint> {
        return annotatedClasses.map { classSymbol ->
            val serviceProvider =
                classSymbol.classId.createNestedClassId(Ids.featureServiceProviderName)
            ContributionHint(contributingClassId = serviceProvider, scope = ClassIds.appScope)
        }
    }

    internal object Key : GeneratedDeclarationKey()

    public class Factory :
        MetroFirDeclarationGenerationExtension.Factory, MetroContributionHintExtension.Factory {
        override fun create(
            session: FirSession,
            options: MetroOptions,
            compatContext: CompatContext,
        ): MetroStationFir = MetroStationFir(session, compatContext)
    }
}
