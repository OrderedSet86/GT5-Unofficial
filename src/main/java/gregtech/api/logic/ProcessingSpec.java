package gregtech.api.logic;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalInt;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.DoubleSupplier;
import java.util.function.Function;
import java.util.function.IntSupplier;
import java.util.function.LongPredicate;
import java.util.function.Predicate;
import java.util.function.ToDoubleBiFunction;
import java.util.function.ToDoubleFunction;
import java.util.function.ToIntBiFunction;
import java.util.function.ToIntFunction;
import java.util.function.ToLongBiFunction;
import java.util.function.ToLongFunction;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;

import net.minecraft.util.EnumChatFormatting;

import gregtech.api.enums.HeatingCoilLevel;
import gregtech.api.metatileentity.implementations.MTEMultiBlockBase;
import gregtech.api.recipe.RecipeMetadataKey;
import gregtech.api.recipe.check.CheckRecipeResult;
import gregtech.api.recipe.check.CheckRecipeResultRegistry;
import gregtech.api.util.GTRecipe;
import gregtech.api.util.GTUtility;
import gregtech.api.util.MultiblockTooltipBuilder;
import gregtech.api.util.OverclockCalculator;

/**
 * A {@code ProcessingSpec} computes how a multiblock runs recipes from the multiblock's energy hatches, mode and
 * {@link ModifierKind} values. Return the spec from {@link MTEMultiBlockBase#getProcessingSpec}. The machine's recipes
 * then run through the spec, and the machine's tooltip comes from the spec. {@link #getModifiers}, {@link #resolve} and
 * {@link #calculate} run without a world. {@link #getModifiers} returns the kinds that the spec's numbers depend on,
 * {@link #resolve} returns every number for one recipe, and {@link #calculate} runs the recipe.
 * <p>
 * Keep one spec per machine class in a static field, or one spec per instance for a machine whose constants depend on
 * the machine's tier. Every number in a spec must reach the tooltip. A builder method that takes numbers writes a
 * tooltip line. Pair a builder method that takes a function of the {@link ProcessingInputs} with
 * {@link Builder#customTooltip} or {@link Builder#noTooltip}.
 */
public final class ProcessingSpec {

    /**
     * The energy a machine's recipes see.
     *
     * @param unlimited    Energy limits neither parallels nor overclocks
     * @param euPerTickCap The most EU/t a run draws, whatever the overclocks cost
     */
    public record Power(long voltage, long amperage, boolean amperageOverclock, boolean unlimited, long euPerTickCap) {

        public Power(long voltage, long amperage, boolean amperageOverclock) {
            this(voltage, amperage, amperageOverclock, false, Long.MAX_VALUE);
        }

        public long availableEuPerTick() {
            return unlimited ? Long.MAX_VALUE : voltage * amperage;
        }
    }

    private record RecipeOverride(long eut, int duration) {}

    public sealed interface OverclockRule {

        /** Recipes don't overclock. Each recipe runs at the recipe's EU/t and duration. */
        record None() implements OverclockRule {}

        record Ratio(double durationDivisor, double euMultiplier) implements OverclockRule {

            public static final Ratio STANDARD = new Ratio(2, 4);
        }
    }

    public enum HeatRule {
        /** Perfect overclocks for every 1800K the machine's heat exceeds the recipe's. */
        OVERCLOCK,
        /** 5% less EU/t for every 900K the machine's heat exceeds the recipe's. */
        DISCOUNT,
        /** Recipes hotter than the machine cannot run. */
        REQUIRED
    }

    private record Heat(ToIntFunction<ProcessingInputs> machineHeat, Set<HeatRule> rules) {}

    /** In tooltip order. */
    public enum Quantity {

        PARALLEL(true),
        /** The formula of this quantity returns a speed. {@link Builder#speed} sets the formula. */
        DURATION(true),
        EU_MODIFIER(true),
        EU_MODIFIER_NOT_LIMITING_PARALLEL(true),
        /**
         * Multiplies the recipe's EU/t. The multiplier applies before overclocks and before the recipe's voltage check.
         */
        RECIPE_EU_MULTIPLIER(true),
        OVERCLOCK(true),
        TIER_SKIPS(false),
        HEAT(false),
        RECIPE_OVERRIDE(false),
        /** The voltage, the amperage, amperage overclocks, the EU/t cap and EU taken or given once per start or run. */
        POWER(false),
        /** Success chance and yield. */
        OUTPUT(false);

        private final boolean settableInVariant;

        Quantity(boolean settableInVariant) {
            this.settableInVariant = settableInVariant;
        }
    }

    private static final ToLongFunction<ProcessingInputs> STANDARD_VOLTAGE = ProcessingInputs::averageVoltage;
    private static final ToLongFunction<ProcessingInputs> STANDARD_AMPERAGE = inputs -> inputs.isSingleRegularHatch()
        ? 1
        : inputs.amperage();

    /** {@code lines} is null for a term from a function of the {@link ProcessingInputs}. */
    private record Term(Formula formula, @Nullable Consumer<MultiblockTooltipBuilder> lines) {}

    /** One number of the spec. {@link #kinds} returns the kinds whose values the formula reads. */
    private sealed interface Formula {

        double apply(ProcessingInputs inputs);

        Set<ModifierKind> kinds();

        record Constant(double value) implements Formula {

            @Override
            public double apply(ProcessingInputs inputs) {
                return value;
            }

            @Override
            public Set<ModifierKind> kinds() {
                return Set.of();
            }
        }

        record Supplied(DoubleSupplier value) implements Formula {

            @Override
            public double apply(ProcessingInputs inputs) {
                return value.getAsDouble();
            }

            @Override
            public Set<ModifierKind> kinds() {
                return Set.of();
            }
        }

        /** {@code base + perTier * tier}. The tier is the value plus the kind's tier offset. */
        record PerTier(double base, double perTier, ModifierKind.IntKind kind) implements Formula {

            @Override
            public double apply(ProcessingInputs inputs) {
                return base + perTier * kind.countedTier(inputs.value(kind));
            }

            @Override
            public Set<ModifierKind> kinds() {
                return Set.of(kind);
            }
        }

        /** {@code base} at the first tier, times {@code factor} per further tier. */
        record CompoundPerTier(double base, double factor, ModifierKind.IntKind kind) implements Formula {

            @Override
            public double apply(ProcessingInputs inputs) {
                return base * GTUtility.powInt(factor, kind.countedTier(inputs.value(kind)) - 1);
            }

            @Override
            public Set<ModifierKind> kinds() {
                return Set.of(kind);
            }
        }

        /** {@code perTier} per voltage tier, counting ULV as LV. */
        record PerVoltageTier(int perTier) implements Formula {

            @Override
            public double apply(ProcessingInputs inputs) {
                return perTier * Math.max(1, inputs.voltageTier());
            }

            @Override
            public Set<ModifierKind> kinds() {
                return Set.of();
            }
        }

        /**
         * From {@code min} to {@code max} as {@code kind} rises from 0 to the max of {@code kind}'s range.
         *
         * @throws IllegalArgumentException if {@link ModifierKind#getRange} is null
         */
        record Rising(double min, double max, ModifierKind.IntKind kind) implements Formula {

            public Rising {
                kind.requireRange();
            }

            @Override
            public double apply(ProcessingInputs inputs) {
                return min + (max - min) * inputs.value(kind)
                    / (double) kind.requireRange()
                        .max();
            }

            @Override
            public Set<ModifierKind> kinds() {
                return Set.of(kind);
            }
        }

        /** {@link Rising} times the voltage tier, rounded down. */
        record RisingPerVoltageTier(Rising rising) implements Formula {

            @Override
            public double apply(ProcessingInputs inputs) {
                return (int) (rising.apply(inputs) * inputs.voltageTier());
            }

            @Override
            public Set<ModifierKind> kinds() {
                return rising.kinds();
            }
        }

        /** A function of the inputs. {@code kinds} are the kinds whose values the function reads. */
        record Custom(ToDoubleFunction<ProcessingInputs> function, Set<ModifierKind> kinds) implements Formula {

            public Custom {
                kinds = Set.copyOf(kinds);
            }

            @Override
            public double apply(ProcessingInputs inputs) {
                return function.applyAsDouble(inputs);
            }
        }
    }

    /** Either a term of the inputs and the term's tooltip lines, or a term that reads the recipe. */
    private sealed interface ParallelTerm {

        record OfInputs(Term term) implements ParallelTerm {}

        record OfRecipe(ToIntBiFunction<ProcessingInputs, GTRecipe> parallel) implements ParallelTerm {}
    }

    private sealed interface Requirement {

        record Custom(BiPredicate<ProcessingInputs, GTRecipe> met,
            BiFunction<ProcessingInputs, GTRecipe, CheckRecipeResult> failure) implements Requirement {}

        /**
         * {@link ProcessingSpec#check} checks this requirement against the {@link ProcessingSpec#getPower} of the built
         * spec.
         */
        record WithinVoltage() implements Requirement {}
    }

    /**
     * @param label Heads a {@link Builder#whenTier} variant's tooltip lines. Null for an {@link Builder#inMode}
     *              variant.
     */
    private record Variant(Predicate<ProcessingInputs> appliesTo, @Nullable String label, @Nullable Integer mode,
        ProcessingSpec terms) {}

    /** {@code complete} is false if a term of the quantity doesn't have lines. */
    private record Described(List<Consumer<MultiblockTooltipBuilder>> lines, boolean complete) {}

    private final List<ParallelTerm> parallel;
    /**
     * The quantities with a single formula. These are the speed, the two EU modifiers and the recipe EU/t multiplier.
     */
    private final EnumMap<Quantity, Term> scalars;
    @Nullable
    private final OverclockRule overclock;
    private final OptionalInt maxTierSkips;
    @Nullable
    private final Heat heat;
    @Nullable
    private final ToIntBiFunction<ProcessingInputs, GTRecipe> duration;
    @Nullable
    private final ToIntBiFunction<ProcessingInputs, GTRecipe> maxOverclocks;
    private final List<Requirement> requirements;
    private final List<Requirement> startRequirements;
    @Nullable
    private final RecipeOverride recipeOverride;
    @Nullable
    private final ToLongFunction<ProcessingInputs> voltage;
    @Nullable
    private final ToLongFunction<ProcessingInputs> amperage;
    private final boolean noAmperageOverclock;
    @Nullable
    private final Predicate<ProcessingInputs> unlimitedEnergy;
    @Nullable
    private final ToLongFunction<ProcessingInputs> euPerTickCap;
    @Nullable
    private final ToLongBiFunction<ProcessingInputs, GTRecipe> startupEu;
    @Nullable
    private final BiFunction<ProcessingInputs, GTRecipe, BigInteger> euPerRun;
    @Nullable
    private final BiFunction<ProcessingInputs, GTRecipe, BigInteger> euGenerated;
    @Nullable
    private final ToDoubleBiFunction<ProcessingInputs, GTRecipe> successChance;
    @Nullable
    private final ToDoubleBiFunction<ProcessingInputs, GTRecipe> outputYield;
    private final EnumMap<Quantity, Described> described;
    private final Map<Quantity, Consumer<MultiblockTooltipBuilder>> customTooltips;
    private final Set<Quantity> noTooltip;
    private final Map<ModifierKind, ModifierKind.Range> modifiers;
    private final List<Variant> variants;
    private final List<MachineMode> modes;
    private final Set<Integer> notCalculatedModes;

    /**
     * @param modifiers The kinds that the spec's numbers depend on, each at the kind's range, or at the spec's range
     *                  for a kind ranged per machine
     */
    private ProcessingSpec(Builder builder, Map<ModifierKind, ModifierKind.Range> modifiers) {
        this.parallel = List.copyOf(builder.parallel);
        this.scalars = new EnumMap<>(builder.scalars);
        this.overclock = builder.overclock;
        this.maxTierSkips = builder.maxTierSkips;
        Heat heat = builder.heatFunction == null ? null
            : new Heat(builder.heatFunction, Collections.unmodifiableSet(EnumSet.copyOf(builder.heatRules)));
        this.heat = heat;
        this.duration = builder.duration;
        this.maxOverclocks = builder.maxOverclocks;
        List<Requirement> requirements = new ArrayList<>();
        if (heat != null && heat.rules()
            .contains(HeatRule.REQUIRED)) {
            requirements.add(
                new Requirement.Custom(
                    (inputs, recipe) -> recipe.mSpecialValue <= heat.machineHeat()
                        .applyAsInt(inputs),
                    (inputs, recipe) -> CheckRecipeResultRegistry.insufficientHeat(recipe.mSpecialValue)));
        }
        requirements.addAll(builder.requirements);
        this.requirements = List.copyOf(requirements);
        this.startRequirements = List.copyOf(builder.startRequirements);
        this.recipeOverride = builder.recipeOverride;
        this.voltage = builder.voltage;
        this.amperage = builder.amperage;
        this.noAmperageOverclock = builder.noAmperageOverclock;
        this.unlimitedEnergy = builder.unlimitedEnergy;
        this.euPerTickCap = builder.euPerTickCap;
        this.startupEu = builder.startupEu;
        this.euPerRun = builder.euPerRun;
        this.euGenerated = builder.euGenerated;
        this.successChance = builder.successChance;
        this.outputYield = builder.outputYield;
        this.described = describeQuantities(builder, heat);
        this.customTooltips = new EnumMap<>(builder.customTooltips);
        this.noTooltip = builder.noTooltip.clone();
        this.modifiers = modifiers;
        this.variants = List.copyOf(builder.variants);
        this.modes = builder.modes == null ? List.of() : List.copyOf(builder.modes);
        this.notCalculatedModes = Set.copyOf(builder.notCalculatedModes);
    }

    @Nonnull
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Returns a map from each kind that a number of the spec depends on to the values a machine takes for the kind. The
     * energy hatches and the mode aren't kinds. The map follows the declaration order.
     */
    @Nonnull
    public Map<ModifierKind, ModifierKind.Range> getModifiers() {
        return modifiers;
    }

    /**
     * Returns a builder of inputs with each kind of {@link #getModifiers} at the value where the machine is best. That
     * value is the max of a {@link ModifierKind#ordered} kind, and the min of any other kind. Neither the energy
     * hatches nor the mode has a best value, so set both on the builder before {@code build()}.
     */
    @Nonnull
    public ProcessingInputs.Builder buildBestInputs() {
        ProcessingInputs.Builder inputs = ProcessingInputs.builder();
        modifiers.forEach((kind, range) -> inputs.value(kind, kind.ordered ? range.max() : range.min()));
        return inputs;
    }

    @Nonnull
    public List<MachineMode> getModes() {
        return modes;
    }

    /**
     * The lowest value of an ordered {@code kind} that passes the recipe's requirements, such as the lowest coil tier
     * hot enough for the recipe. The search is binary. A higher value of an ordered kind never fails a requirement that
     * a lower value passes.
     *
     * @throws IllegalArgumentException if {@code kind} isn't {@link ModifierKind#ordered}, or isn't a key of
     *                                  {@link #getModifiers}
     */
    @Nonnull
    public OptionalInt findLowestPassing(@Nonnull ModifierKind.IntKind kind, @Nonnull GTRecipe recipe,
        @Nonnull ProcessingInputs inputs) {
        if (!kind.ordered) throw new IllegalArgumentException(kind + " is not ordered");
        ModifierKind.Range range = modifiers.get(kind);
        if (range == null) throw new IllegalArgumentException(kind + " is not a key of getModifiers()");
        LongPredicate passes = value -> {
            ProcessingInputs candidate = inputs.toBuilder()
                .value(kind, (int) value)
                .build();
            return check(applyRecipeCost(recipe, candidate), candidate).wasSuccessful();
        };
        if (!passes.test(range.max())) return OptionalInt.empty();

        long low = range.min();
        long high = range.max();
        while (low < high) {
            long middle = low + (high - low) / 2;
            if (passes.test(middle)) high = middle;
            else low = middle + 1;
        }
        return OptionalInt.of((int) low);
    }

    /**
     * Returns the run from idle. The run has unlimited inputs and output space.
     *
     * @throws IllegalArgumentException if the inputs lack a value for a kind of {@link #getModifiers}
     */
    @Nonnull
    public ProcessingRun calculate(@Nonnull GTRecipe recipe, @Nonnull ProcessingInputs inputs) {
        return resolve(recipe, inputs).calculate();
    }

    /**
     * @throws IllegalArgumentException if {@link #canCalculate} is false for the mode, or if the inputs lack a value
     *                                  for a kind of {@link #getModifiers}
     */
    @Nonnull
    public ResolvedRecipe resolve(@Nonnull GTRecipe recipe, @Nonnull ProcessingInputs inputs) {
        if (!canCalculate(inputs.mode())) {
            throw new IllegalArgumentException("the spec does not calculate mode " + inputs.mode());
        }
        return resolveInAnyMode(recipe, inputs);
    }

    /** False in the modes set with {@link Builder#notCalculatedIn}. */
    public boolean canCalculate(int mode) {
        return !notCalculatedModes.contains(mode);
    }

    /**
     * Resolves the recipe as {@link #resolve} does. This method also resolves the recipe in the modes set with
     * {@link Builder#notCalculatedIn}.
     *
     * @throws IllegalArgumentException if the inputs lack a kind the spec reads
     */
    @Nonnull
    public ResolvedRecipe resolveInAnyMode(@Nonnull GTRecipe recipe, @Nonnull ProcessingInputs inputs) {
        for (ModifierKind kind : modifiers.keySet()) {
            if (!inputs.has(kind)) throw new IllegalArgumentException("no " + kind + " value given");
        }
        GTRecipe run = applyRecipeCost(recipe, inputs);
        return new ResolvedRecipe(
            run,
            duration == null ? run.mDuration : duration.applyAsInt(inputs, run),
            getPower(inputs),
            computeMaxParallel(inputs, run),
            getDurationMultiplier(inputs),
            getEuModifier(inputs),
            getEuModifierNotLimitingParallel(inputs),
            new ResolvedRecipe.Overclock(
                getOverclock(inputs),
                maxOverclocks == null ? OptionalInt.empty() : OptionalInt.of(maxOverclocks.applyAsInt(inputs, run)),
                getMaxTierSkips(),
                heat == null ? null
                    : new ResolvedRecipe.Heat(
                        heat.machineHeat()
                            .applyAsInt(inputs),
                        run.mSpecialValue,
                        heat.rules()
                            .contains(HeatRule.OVERCLOCK),
                        heat.rules()
                            .contains(HeatRule.DISCOUNT))),
            check(run, inputs),
            firstFailing(startRequirements, run, inputs),
            new ProcessingRun.RunEu(
                BigInteger.valueOf(startupEu == null ? 0 : startupEu.applyAsLong(inputs, run)),
                euPerRun == null ? BigInteger.ZERO : euPerRun.apply(inputs, run),
                euGenerated == null ? BigInteger.ZERO : euGenerated.apply(inputs, run)),
            successChance == null && outputYield == null ? ProcessingRun.Output.CERTAIN
                : new ProcessingRun.Output(
                    successChance == null ? 1 : successChance.applyAsDouble(inputs, run),
                    outputYield == null ? 1 : outputYield.applyAsDouble(inputs, run)));
    }

    /** At least 1. Leaves out the terms of {@link Builder#parallelPerRecipe}. */
    public int getMaxParallel(@Nonnull ProcessingInputs inputs) {
        return computeMaxParallel(inputs, null);
    }

    private int computeMaxParallel(ProcessingInputs inputs, @Nullable GTRecipe recipe) {
        int sum = 0;
        for (ParallelTerm term : selectSetting(inputs, spec -> spec.parallel, terms -> !terms.isEmpty())) {
            sum += switch (term) {
                case ParallelTerm.OfInputs ofInputs -> (int) ofInputs.term().formula().apply(inputs);
                case ParallelTerm.OfRecipe ofRecipe -> recipe == null ? 0
                    : ofRecipe.parallel().applyAsInt(inputs, recipe);
            };
        }
        return Math.max(1, sum);
    }

    private double getDurationMultiplier(@Nonnull ProcessingInputs inputs) {
        return 1 / computeScalar(inputs, Quantity.DURATION);
    }

    private double getEuModifier(@Nonnull ProcessingInputs inputs) {
        return computeScalar(inputs, Quantity.EU_MODIFIER);
    }

    private double getEuModifierNotLimitingParallel(@Nonnull ProcessingInputs inputs) {
        return computeScalar(inputs, Quantity.EU_MODIFIER_NOT_LIMITING_PARALLEL);
    }

    /** {@link OverclockRule.Ratio#STANDARD} where neither the spec nor a matching variant sets a ratio. */
    private OverclockRule getOverclock(@Nonnull ProcessingInputs inputs) {
        OverclockRule rule = selectSetting(inputs, spec -> spec.overclock, Objects::nonNull);
        return rule == null ? OverclockRule.Ratio.STANDARD : rule;
    }

    /** {@link Integer#MAX_VALUE} for unlimited. */
    public int getMaxTierSkips() {
        return maxTierSkips.orElse(OverclockCalculator.DEFAULT_MAX_TIER_SKIPS);
    }

    /** @throws IllegalStateException if the spec doesn't have heat */
    public int getMachineHeat(@Nonnull ProcessingInputs inputs) {
        if (heat == null) throw new IllegalStateException("the spec has no heat");
        return heat.machineHeat()
            .applyAsInt(inputs);
    }

    @Nonnull
    public Power getPower(@Nonnull ProcessingInputs inputs) {
        return new Power(
            (voltage == null ? STANDARD_VOLTAGE : voltage).applyAsLong(inputs),
            (amperage == null ? STANDARD_AMPERAGE : amperage).applyAsLong(inputs),
            !noAmperageOverclock,
            unlimitedEnergy != null && unlimitedEnergy.test(inputs),
            euPerTickCap == null ? Long.MAX_VALUE : euPerTickCap.applyAsLong(inputs));
    }

    /**
     * Returns the first requirement the recipe fails at these inputs, or success. Heat is checked first, then the
     * requirements in the order the builder added them.
     */
    @Nonnull
    public CheckRecipeResult check(@Nonnull GTRecipe recipe, @Nonnull ProcessingInputs inputs) {
        return firstFailing(requirements, recipe, inputs);
    }

    private CheckRecipeResult firstFailing(List<Requirement> requirements, GTRecipe recipe,
        ProcessingInputs inputs) {
        for (Requirement requirement : requirements) {
            CheckRecipeResult result = switch (requirement) {
                case Requirement.Custom custom -> custom.met()
                    .test(inputs, recipe) ? CheckRecipeResultRegistry.SUCCESSFUL
                        : custom.failure()
                            .apply(inputs, recipe);
                case Requirement.WithinVoltage _ -> recipe.mEUt <= getPower(inputs).voltage()
                    ? CheckRecipeResultRegistry.SUCCESSFUL
                    : CheckRecipeResultRegistry.insufficientPower(recipe.mEUt);
            };
            if (!result.wasSuccessful()) return result;
        }
        return CheckRecipeResultRegistry.SUCCESSFUL;
    }

    private GTRecipe applyRecipeCost(GTRecipe recipe, ProcessingInputs inputs) {
        double euMultiplier = computeScalar(inputs, Quantity.RECIPE_EU_MULTIPLIER);
        if (recipeOverride == null && euMultiplier == 1) return recipe;
        GTRecipe copy = recipe.copy();
        // a cached copy would be multiplied again at the next check
        copy.mCanBeBuffered = false;
        if (recipeOverride != null) {
            copy.mEUt = GTUtility.safeInt(recipeOverride.eut(), 0);
            copy.mDuration = recipeOverride.duration();
        }
        if (euMultiplier != 1) copy.mEUt = GTUtility.safeInt((long) (copy.mEUt * euMultiplier), 0);
        return copy;
    }

    private double computeScalar(ProcessingInputs inputs, Quantity quantity) {
        Term term = selectSetting(inputs, spec -> spec.scalars.get(quantity), Objects::nonNull);
        return term == null ? 1 : term.formula.apply(inputs);
    }

    /** The first matching variant's setting, else the spec's setting. */
    private <T> T selectSetting(ProcessingInputs inputs, Function<ProcessingSpec, T> setting, Predicate<T> isSet) {
        for (Variant variant : variants) {
            T variantSetting = setting.apply(variant.terms);
            if (isSet.test(variantSetting) && variant.appliesTo.test(inputs)) return variantSetting;
        }
        return setting.apply(this);
    }

    private boolean sets(Quantity quantity) {
        if (described.containsKey(quantity)) return true;
        for (Variant variant : variants) if (variant.terms.sets(quantity)) return true;
        return false;
    }

    /** The quantities the spec sets with no tooltip line. */
    private Set<Quantity> findUndescribed() {
        Set<Quantity> overridden = getOverriddenQuantities();
        EnumSet<Quantity> undescribed = EnumSet.noneOf(Quantity.class);
        for (Quantity quantity : Quantity.values()) {
            if (overridden.contains(quantity)) continue;
            if (!isComplete(quantity)) undescribed.add(quantity);
            for (Variant variant : variants) {
                if (!variant.terms.getOverriddenQuantities()
                    .contains(quantity) && !variant.terms.isComplete(quantity)) undescribed.add(quantity);
            }
        }
        return undescribed;
    }

    private boolean isComplete(Quantity quantity) {
        Described quantityDescribed = described.get(quantity);
        return quantityDescribed == null || quantityDescribed.complete;
    }

    /**
     * Writes the lines in {@link Quantity} order, then the lines of each {@link Builder#whenTier} variant under the
     * variant's label. {@link #describeMode} writes the lines of each mode.
     */
    public void describe(@Nonnull MultiblockTooltipBuilder tt) {
        writeLines(tt, EnumSet.noneOf(Quantity.class));
        for (Variant variant : variants) if (variant.mode == null) writeHeaded(tt, variant);
    }

    /**
     * Writes the {@link Builder#inMode} lines of one mode into the mode's tooltip section. The lines don't include the
     * mode's name.
     *
     * @throws IllegalArgumentException if the spec doesn't have {@link Builder#inMode} terms for {@code mode}
     */
    public void describeMode(@Nonnull MultiblockTooltipBuilder tt, @Nonnull MachineMode mode) {
        int index = modes.indexOf(mode);
        boolean any = false;
        for (Variant variant : variants) {
            if (!Objects.equals(variant.mode, index)) continue;
            any = true;
            variant.terms.writeLines(tt, getOverriddenQuantities());
        }
        if (!any) throw new IllegalArgumentException("no inMode terms for " + mode.nameKey());
    }

    private void writeHeaded(MultiblockTooltipBuilder tt, Variant variant) {
        MultiblockTooltipBuilder lines = new MultiblockTooltipBuilder();
        variant.terms.writeLines(lines, getOverriddenQuantities());
        tt.addLinesFrom(EnumChatFormatting.WHITE + variant.label + EnumChatFormatting.GRAY + ": ", lines);
    }

    private EnumSet<Quantity> getOverriddenQuantities() {
        EnumSet<Quantity> overridden = EnumSet.copyOf(noTooltip);
        overridden.addAll(customTooltips.keySet());
        return overridden;
    }

    private void writeLines(MultiblockTooltipBuilder tt, Set<Quantity> skip) {
        Set<Consumer<MultiblockTooltipBuilder>> customWritten = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Quantity quantity : Quantity.values()) {
            if (skip.contains(quantity) || noTooltip.contains(quantity)) continue;
            Consumer<MultiblockTooltipBuilder> custom = customTooltips.get(quantity);
            if (custom != null) {
                // one customTooltip can cover several quantities
                if (customWritten.add(custom)) custom.accept(tt);
                continue;
            }
            Described quantityDescribed = described.get(quantity);
            if (quantityDescribed != null) quantityDescribed.lines.forEach(line -> line.accept(tt));
        }
    }

    /** Builds each quantity's tooltip lines from the builder's settings. */
    private static EnumMap<Quantity, Described> describeQuantities(Builder builder, @Nullable Heat heat) {
        EnumMap<Quantity, Described> described = new EnumMap<>(Quantity.class);
        if (!builder.parallel.isEmpty()) {
            List<Consumer<MultiblockTooltipBuilder>> lines = new ArrayList<>();
            boolean complete = true;
            for (ParallelTerm term : builder.parallel) {
                if (term instanceof ParallelTerm.OfInputs ofInputs && ofInputs.term().lines != null) {
                    lines.add(ofInputs.term().lines);
                } else {
                    complete = false;
                }
            }
            described.put(Quantity.PARALLEL, new Described(lines, complete));
        }
        builder.scalars.forEach((quantity, term) -> {
            boolean perRecipe = quantity == Quantity.DURATION && builder.duration != null;
            described.put(
                quantity,
                new Described(term.lines == null ? List.of() : List.of(term.lines), term.lines != null && !perRecipe));
        });
        if (builder.duration != null && !builder.scalars.containsKey(Quantity.DURATION)) {
            described.put(Quantity.DURATION, new Described(List.of(), false));
        }
        if (builder.overclock != null || builder.maxOverclocks != null) {
            List<Consumer<MultiblockTooltipBuilder>> lines = new ArrayList<>();
            if (builder.overclock instanceof OverclockRule.Ratio ratio && !ratio.equals(OverclockRule.Ratio.STANDARD)) {
                lines.add(tt -> tt.addOverclockRatioInfo(ratio.euMultiplier(), ratio.durationDivisor()));
            }
            if (builder.maxOverclocksTooltip != null) lines.add(builder.maxOverclocksTooltip);
            described.put(
                Quantity.OVERCLOCK,
                new Described(lines, builder.maxOverclocks == null || builder.maxOverclocksTooltip != null));
        }
        if (builder.maxTierSkips.isPresent()) {
            int skips = builder.maxTierSkips.getAsInt();
            List<Consumer<MultiblockTooltipBuilder>> lines = skips == Integer.MAX_VALUE
                ? List.of(MultiblockTooltipBuilder::addUnlimitedTierSkips)
                : skips > 1 ? List.of(tt -> tt.addMaxTierSkips(skips)) : List.of();
            described.put(Quantity.TIER_SKIPS, new Described(lines, true));
        }
        if (heat != null) {
            List<Consumer<MultiblockTooltipBuilder>> lines = new ArrayList<>();
            lines.add(builder.heatTooltip);
            if (heat.rules()
                .contains(HeatRule.DISCOUNT)) lines.add(MultiblockTooltipBuilder::addHeatDiscountInfo);
            if (heat.rules()
                .contains(HeatRule.OVERCLOCK)) lines.add(MultiblockTooltipBuilder::addHeatOverclockInfo);
            described.put(Quantity.HEAT, new Described(lines, true));
        }
        if (builder.recipeOverride != null) {
            RecipeOverride override = builder.recipeOverride;
            described.put(
                Quantity.RECIPE_OVERRIDE,
                new Described(List.of(tt -> tt.addRecipeOverrideInfo(override.eut(), override.duration())), true));
        }
        if (builder.startupEu != null || builder.euPerRun != null
            || builder.euGenerated != null
            || !builder.startRequirements.isEmpty()
            || builder.voltage != null
            || builder.amperage != null
            || builder.noAmperageOverclock
            || builder.unlimitedEnergy != null
            || builder.euPerTickCap != null) {
            described.put(Quantity.POWER, new Described(List.of(), false));
        }
        if (builder.successChance != null || builder.outputYield != null) {
            described.put(Quantity.OUTPUT, new Described(List.of(), false));
        }
        return described;
    }

    public static final class Builder {

        private final List<ParallelTerm> parallel = new ArrayList<>();
        private final EnumMap<Quantity, Term> scalars = new EnumMap<>(Quantity.class);
        private OverclockRule overclock;
        private OptionalInt maxTierSkips = OptionalInt.empty();
        private ToIntFunction<ProcessingInputs> heatFunction;
        private Consumer<MultiblockTooltipBuilder> heatTooltip;
        private final EnumSet<HeatRule> heatRules = EnumSet.noneOf(HeatRule.class);
        private RecipeOverride recipeOverride;
        private final EnumMap<Quantity, Consumer<MultiblockTooltipBuilder>> customTooltips = new EnumMap<>(
            Quantity.class);
        private final EnumSet<Quantity> noTooltip = EnumSet.noneOf(Quantity.class);
        private List<MachineMode> modes;
        private final List<Variant> variants = new ArrayList<>();
        private final Set<Integer> notCalculatedModes = new HashSet<>();
        private ToIntBiFunction<ProcessingInputs, GTRecipe> duration;
        private ToIntBiFunction<ProcessingInputs, GTRecipe> maxOverclocks;
        private Consumer<MultiblockTooltipBuilder> maxOverclocksTooltip;
        private final List<Requirement> requirements = new ArrayList<>();
        private final List<Requirement> startRequirements = new ArrayList<>();
        private ToLongFunction<ProcessingInputs> voltage;
        private ToLongFunction<ProcessingInputs> amperage;
        private boolean noAmperageOverclock;
        private Predicate<ProcessingInputs> unlimitedEnergy;
        private ToLongFunction<ProcessingInputs> euPerTickCap;
        private ToLongBiFunction<ProcessingInputs, GTRecipe> startupEu;
        private BiFunction<ProcessingInputs, GTRecipe, BigInteger> euPerRun;
        private BiFunction<ProcessingInputs, GTRecipe, BigInteger> euGenerated;
        private ToDoubleBiFunction<ProcessingInputs, GTRecipe> successChance;
        private ToDoubleBiFunction<ProcessingInputs, GTRecipe> outputYield;
        /** The kinds that the spec's numbers depend on. A null range means the kind's range. */
        private final Map<ModifierKind, ModifierKind.Range> kinds = new LinkedHashMap<>();

        private Builder() {}

        /**
         * Sets the range of a kind ranged per machine. The kind's values run from {@code min} to {@code max}.
         *
         * @throws IllegalArgumentException if {@link ModifierKind#getRange} is not null
         */
        public Builder range(@Nonnull ModifierKind kind, long min, long max) {
            if (kind.getRange() != null) throw new IllegalArgumentException(
                kind + " has a range on the kind. Call range() only for a kind ranged per machine");
            this.kinds.put(kind, new ModifierKind.Range(min, max));
            return this;
        }

        /** Parallel terms add up. */
        public Builder parallel(int parallel) {
            return parallelTerm(new Formula.Constant(parallel), tt -> tt.addStaticParallelInfo(parallel));
        }

        /** Pass a supplier for a value that can change, such as a config value. */
        public Builder parallel(@Nonnull IntSupplier parallel) {
            return parallelTerm(
                new Formula.Supplied(parallel::getAsInt),
                tt -> tt.addStaticParallelInfo(parallel.getAsInt()));
        }

        public Builder parallelPerTier(int parallel, @Nonnull ModifierKind.IntKind kind) {
            return parallelTerm(
                new Formula.PerTier(0, parallel, kind),
                tt -> tt.addDynamicParallelInfo(parallel, kind));
        }

        /**
         * {@code parallel} times {@code factor} per tier of {@code kind}. A {@code parallel} of 4 and a {@code factor}
         * of 2 give 8 at the first tier.
         */
        public Builder parallelCompoundPerTier(int parallel, int factor, @Nonnull ModifierKind.IntKind kind) {
            return parallelTerm(
                new Formula.CompoundPerTier(parallel * factor, factor, kind),
                tt -> tt.addStaticParallelInfo(parallel)
                    .addDynamicMultiplicativeParallelInfo(factor, kind));
        }

        /**
         * From {@code min} to {@code max} per voltage tier as {@code kind} rises from 0 to the max of {@code kind}'s
         * range.
         *
         * @throws IllegalArgumentException if {@link ModifierKind#getRange} is null
         */
        public Builder parallelPerVoltageTierRising(int min, int max, @Nonnull ModifierKind.IntKind kind) {
            return parallelTerm(
                new Formula.RisingPerVoltageTier(new Formula.Rising(min, max, kind)),
                tt -> tt.addRisingParallelPerVoltageTierInfo(min, max, kind));
        }

        /** Counts ULV as LV. {@code parallelPerTier(parallel, VOLTAGE)} counts ULV as 0. */
        public Builder parallelPerVoltageTier(int parallel) {
            return parallelTerm(new Formula.PerVoltageTier(parallel), tt -> tt.addVoltageParallelInfo(parallel));
        }

        /** @param kinds The kinds whose values {@code parallel} reads */
        public Builder parallel(@Nonnull ToIntFunction<ProcessingInputs> parallel, @Nonnull ModifierKind... kinds) {
            return parallelTerm(new Formula.Custom(parallel::applyAsInt, Set.of(kinds)), null);
        }

        /** Adds a parallel that depends on the recipe. */
        public Builder parallelPerRecipe(@Nonnull ToIntBiFunction<ProcessingInputs, GTRecipe> parallel) {
            this.parallel.add(new ParallelTerm.OfRecipe(parallel));
            return this;
        }

        private Builder parallelTerm(Formula formula, @Nullable Consumer<MultiblockTooltipBuilder> lines) {
            addKinds(formula.kinds());
            this.parallel.add(new ParallelTerm.OfInputs(new Term(formula, lines)));
            return this;
        }

        /**
         * Adds kinds that the spec's numbers depend on. Pass the kinds whose values a requirement or a per-recipe
         * function reads.
         */
        public Builder dependsOn(@Nonnull ModifierKind... kinds) {
            addKinds(List.of(kinds));
            return this;
        }

        private void addKinds(Iterable<ModifierKind> kinds) {
            for (ModifierKind kind : kinds) {
                if (kind != ModifierKind.VOLTAGE) this.kinds.putIfAbsent(kind, null);
            }
        }

        /** A speed of 2.5 is 250% speed. Recipes then take 1 / 2.5 of the time. */
        public Builder speed(double speed) {
            return scalar(Quantity.DURATION, new Formula.Constant(speed), tt -> tt.addStaticSpeedInfo((float) speed));
        }

        /** @param kinds The kinds whose values {@code speed} reads */
        public Builder speed(@Nonnull ToDoubleFunction<ProcessingInputs> speed, @Nonnull ModifierKind... kinds) {
            return scalar(Quantity.DURATION, new Formula.Custom(speed, Set.of(kinds)), null);
        }

        /**
         * {@code base} plus {@code perTier} per tier of {@code kind}. A {@code base} of 1 and a {@code perTier} of 1
         * give 200% at the first tier.
         */
        public Builder speedPerTier(double base, double perTier, @Nonnull ModifierKind.IntKind kind) {
            return scalar(
                Quantity.DURATION,
                new Formula.PerTier(base, perTier, kind),
                tt -> tt.addSpeedPerTierInfo((float) base, (float) perTier, kind));
        }

        /**
         * From {@code min} to {@code max} speed as {@code kind} rises from 0 to the max of {@code kind}'s range.
         *
         * @throws IllegalArgumentException if {@link ModifierKind#getRange} is null
         */
        public Builder speedRising(double min, double max, @Nonnull ModifierKind.IntKind kind) {
            return scalar(
                Quantity.DURATION,
                new Formula.Rising(min, max, kind),
                tt -> tt.addRisingSpeedInfo((float) min, (float) max, kind));
        }

        public Builder euModifier(double euModifier) {
            return scalar(
                Quantity.EU_MODIFIER,
                new Formula.Constant(euModifier),
                tt -> tt.addStaticEuEffInfo((float) euModifier));
        }

        /** @param kinds The kinds whose values {@code euModifier} reads */
        public Builder euModifier(@Nonnull ToDoubleFunction<ProcessingInputs> euModifier,
            @Nonnull ModifierKind... kinds) {
            return scalar(Quantity.EU_MODIFIER, new Formula.Custom(euModifier, Set.of(kinds)), null);
        }

        /** Sets {@link Quantity#RECIPE_EU_MULTIPLIER}. The EU/t stops at {@link Integer#MAX_VALUE}. */
        public Builder recipeEuMultiplier(double multiplier) {
            return scalar(
                Quantity.RECIPE_EU_MULTIPLIER,
                new Formula.Constant(multiplier),
                tt -> tt.addRecipeEuMultiplierInfo(multiplier));
        }

        /** @param kinds The kinds whose values {@code euModifier} reads */
        public Builder euModifierNotLimitingParallel(@Nonnull ToDoubleFunction<ProcessingInputs> euModifier,
            @Nonnull ModifierKind... kinds) {
            return scalar(
                Quantity.EU_MODIFIER_NOT_LIMITING_PARALLEL,
                new Formula.Custom(euModifier, Set.of(kinds)),
                null);
        }

        private Builder scalar(Quantity quantity, Formula formula, @Nullable Consumer<MultiblockTooltipBuilder> lines) {
            addKinds(formula.kinds());
            scalars.put(quantity, new Term(formula, lines));
            return this;
        }

        public Builder noOverclock() {
            this.overclock = new OverclockRule.None();
            return this;
        }

        public Builder overclock(double durationDivisor, double euMultiplier) {
            this.overclock = new OverclockRule.Ratio(durationDivisor, euMultiplier);
            return this;
        }

        public Builder unlimitedTierSkips() {
            return maxTierSkips(Integer.MAX_VALUE);
        }

        /** Values of 1 and below don't get a tooltip line. */
        public Builder maxTierSkips(int tierSkips) {
            this.maxTierSkips = OptionalInt.of(tierSkips);
            return this;
        }

        /** Replaces the recipe's duration with {@code ticks}. The duration is in ticks before overclocks. */
        public Builder durationPerRecipe(@Nonnull ToIntBiFunction<ProcessingInputs, GTRecipe> ticks) {
            this.duration = ticks;
            return this;
        }

        public Builder maxOverclocksPerRecipe(@Nonnull ToIntBiFunction<ProcessingInputs, GTRecipe> maxOverclocks,
            @Nonnull Consumer<MultiblockTooltipBuilder> tooltip) {
            this.maxOverclocksTooltip = tooltip;
            return maxOverclocksPerRecipe(maxOverclocks);
        }

        /** Caps the overclocks per recipe. */
        public Builder maxOverclocksPerRecipe(@Nonnull ToIntBiFunction<ProcessingInputs, GTRecipe> maxOverclocks) {
            this.maxOverclocks = maxOverclocks;
            return this;
        }

        private static final ToIntFunction<ProcessingInputs> COIL_HEAT = inputs -> (int) HeatingCoilLevel
            .getFromTier((byte) inputs.value(ModifierKind.COIL))
            .getHeat();

        /** Coil heat, plus {@code heatPerTier} K for every voltage tier past {@code baseVoltageTier}. */
        public Builder coilHeatPerVoltageTier(int heatPerTier, int baseVoltageTier, @Nonnull HeatRule... rules) {
            this.heatFunction = inputs -> COIL_HEAT.applyAsInt(inputs)
                + heatPerTier * (inputs.voltageTier() - baseVoltageTier);
            Collections.addAll(this.heatRules, rules);
            addKinds(List.of(ModifierKind.COIL));
            this.heatTooltip = tt -> tt.addHeatPerVoltageTierInfo(heatPerTier, baseVoltageTier);
            return this;
        }

        /** Replaces every recipe's cost. */
        public Builder recipeOverride(long eut, int duration) {
            this.recipeOverride = new RecipeOverride(eut, duration);
            return this;
        }

        /**
         * Refuses a recipe whose EU/t is above the spec's voltage. The result is
         * {@link CheckRecipeResultRegistry#insufficientPower}.
         */
        public Builder requiresRecipeWithinVoltage() {
            this.requirements.add(new Requirement.WithinVoltage());
            return this;
        }

        /** Refuses a recipe whose {@code flag} is true. The result is {@link CheckRecipeResultRegistry#NO_RECIPE}. */
        public Builder refusesRecipesFlagged(@Nonnull RecipeMetadataKey<Boolean> flag) {
            return requires(
                (inputs, recipe) -> !recipe.getMetadataOrDefault(flag, false),
                (inputs, recipe) -> CheckRecipeResultRegistry.NO_RECIPE);
        }

        /** Refuses a recipe where {@code met} is false. {@code failure} gives the result. */
        public Builder requires(@Nonnull BiPredicate<ProcessingInputs, GTRecipe> met,
            @Nonnull BiFunction<ProcessingInputs, GTRecipe, CheckRecipeResult> failure) {
            this.requirements.add(new Requirement.Custom(met, failure));
            return this;
        }

        /** All hatch EU as one amp. */
        public Builder powerAtOneAmp() {
            return power(ProcessingInputs::totalEu, inputs -> 1);
        }

        /** Uses both amps of a lone regular hatch too. */
        public Builder allAmps() {
            return power(STANDARD_VOLTAGE, ProcessingInputs::amperage);
        }

        /**
         * Replaces the standard power. The standard power is the average hatch voltage and all amps, but only 1 A of a
         * lone regular hatch.
         */
        public Builder power(@Nonnull ToLongFunction<ProcessingInputs> voltage,
            @Nonnull ToLongFunction<ProcessingInputs> amperage) {
            this.voltage = voltage;
            this.amperage = amperage;
            return this;
        }

        /** Extra amps raise the parallels. The overclocks don't use the extra amps. */
        public Builder noAmperageOverclock() {
            this.noAmperageOverclock = true;
            return this;
        }

        public Builder euPerTickCap(@Nonnull ToLongFunction<ProcessingInputs> euPerTickCap) {
            this.euPerTickCap = euPerTickCap;
            return this;
        }

        /**
         * When {@code isUnlimited} returns true for the inputs, energy limits neither the parallels nor the overclocks.
         * {@link #requiresRecipeWithinVoltage} still compares the recipe's EU/t with the voltage.
         */
        public Builder unlimitedEnergy(@Nonnull Predicate<ProcessingInputs> isUnlimited) {
            this.unlimitedEnergy = isUnlimited;
            return this;
        }

        /** A requirement to start from idle, such as enough power to ignite. Part of {@link Quantity#POWER}. */
        public Builder requiresToStart(@Nonnull BiPredicate<ProcessingInputs, GTRecipe> met,
            @Nonnull BiFunction<ProcessingInputs, GTRecipe, CheckRecipeResult> failure) {
            this.startRequirements.add(new Requirement.Custom(met, failure));
            return this;
        }

        /** EU taken once when the machine starts from idle. */
        public Builder startupEuPerRecipe(@Nonnull ToLongBiFunction<ProcessingInputs, GTRecipe> eu) {
            this.startupEu = eu;
            return this;
        }

        /** EU taken when each run starts, besides EU/t. */
        public Builder euPerRunPerRecipe(@Nonnull BiFunction<ProcessingInputs, GTRecipe, BigInteger> eu) {
            this.euPerRun = eu;
            return this;
        }

        /** EU given when each run ends. */
        public Builder euGeneratedPerRecipe(@Nonnull BiFunction<ProcessingInputs, GTRecipe, BigInteger> eu) {
            this.euGenerated = eu;
            return this;
        }

        /** Sets the chance that each parallel succeeds. The chance is a fraction of 1. */
        public Builder successChancePerRecipe(@Nonnull ToDoubleBiFunction<ProcessingInputs, GTRecipe> chance) {
            this.successChance = chance;
            return this;
        }

        /** Multiplies the outputs of each parallel that succeeds. */
        public Builder outputYieldPerRecipe(@Nonnull ToDoubleBiFunction<ProcessingInputs, GTRecipe> yield) {
            this.outputYield = yield;
            return this;
        }

        public Builder customTooltip(@Nonnull Quantity quantity, @Nonnull Consumer<MultiblockTooltipBuilder> lines) {
            this.customTooltips.put(quantity, lines);
            return this;
        }

        /**
         * Writes one block of lines for several quantities. The block goes where the line of the first quantity would
         * be.
         */
        public Builder customTooltip(@Nonnull Set<Quantity> quantities,
            @Nonnull Consumer<MultiblockTooltipBuilder> lines) {
            for (Quantity quantity : quantities) this.customTooltips.put(quantity, lines);
            return this;
        }

        /** Marks numbers whose tooltip lines are elsewhere, or that don't get a tooltip line. */
        public Builder noTooltip(@Nonnull Quantity... quantities) {
            Collections.addAll(this.noTooltip, quantities);
            return this;
        }

        /**
         * A mode whose runs the spec doesn't model. In that mode, {@link ProcessingSpec#canCalculate} is false and
         * {@link ProcessingSpec#resolve} throws.
         */
        public Builder notCalculatedIn(@Nonnull MachineMode mode) {
            this.notCalculatedModes.add(indexOf(mode));
            return this;
        }

        /**
         * The machine's modes in mode button order. Call this before {@link #inMode} and {@link #notCalculatedIn}.
         *
         * @throws IllegalArgumentException if a mode is listed twice
         */
        public Builder modes(@Nonnull List<MachineMode> modes) {
            Objects.requireNonNull(modes, "declare the modes before the spec");
            if (new HashSet<>(modes).size() != modes.size())
                throw new IllegalArgumentException("a mode is listed twice");
            this.modes = modes;
            return this;
        }

        /**
         * Replaces the spec's terms in one mode. {@link ProcessingSpec#describeMode} writes the lines of those terms.
         */
        public Builder inMode(@Nonnull MachineMode mode, @Nonnull Consumer<Builder> terms) {
            int index = indexOf(mode);
            this.variants.add(new Variant(inputs -> inputs.mode() == index, null, index, variantTerms(terms)));
            return this;
        }

        private int indexOf(MachineMode mode) {
            if (modes == null) throw new IllegalStateException("call modes() first");
            int index = modes.indexOf(mode);
            if (index < 0) throw new IllegalArgumentException(mode.nameKey() + " is not one of modes()");
            return index;
        }

        /** Replaces the spec's terms at one value. The lines are headed by the kind's label for that value. */
        public Builder whenTier(@Nonnull ModifierKind.IntKind kind, int value, @Nonnull Consumer<Builder> terms) {
            addKinds(List.of(kind));
            this.variants
                .add(new Variant(inputs -> inputs.value(kind) == value, kind.label(value), null, variantTerms(terms)));
            return this;
        }

        /**
         * Returns the terms of one variant, checked. This method adds the variant's kinds to this builder.
         *
         * @throws IllegalArgumentException for a setting that must be the same in every mode and tier
         */
        private ProcessingSpec variantTerms(Consumer<Builder> terms) {
            Builder variant = new Builder();
            terms.accept(variant);
            if (!variant.variants.isEmpty() || variant.modes != null || !variant.notCalculatedModes.isEmpty()) {
                throw new IllegalArgumentException("a mode or tier takes terms and their tooltips only");
            }
            if (!variant.requirements.isEmpty()) {
                throw new IllegalArgumentException("requirements apply in every mode");
            }
            // the kinds of a variant are ranged in the parent spec
            ProcessingSpec spec = variant.build(false);
            for (Quantity quantity : Quantity.values()) {
                if (spec.sets(quantity) && !quantity.settableInVariant) {
                    throw new IllegalArgumentException(quantity + " cannot differ by mode or tier");
                }
            }
            if (variant.hasRecipeTerm()) {
                throw new IllegalArgumentException("terms that read the recipe apply in every mode");
            }
            if (variant.overclock instanceof OverclockRule.None) {
                throw new IllegalArgumentException("noOverclock applies in every mode");
            }
            variant.kinds.forEach(this.kinds::putIfAbsent);
            return spec;
        }

        private boolean hasRecipeTerm() {
            for (ParallelTerm term : parallel) {
                if (term instanceof ParallelTerm.OfRecipe) return true;
            }
            return maxOverclocks != null || duration != null;
        }

        /**
         * @throws IllegalStateException if a number of the spec depends on a kind without a range, or if a number of
         *                               the spec doesn't have a tooltip line
         */
        @Nonnull
        public ProcessingSpec build() {
            ProcessingSpec spec = build(true);
            Set<Quantity> undescribed = spec.findUndescribed();
            if (!undescribed.isEmpty()) throw new IllegalStateException(
                "the spec has no tooltip line for " + undescribed
                    + ". Use a builder method that takes numbers, customTooltip() or noTooltip()");
            return spec;
        }

        private ProcessingSpec build(boolean needsRanges) {
            Map<ModifierKind, ModifierKind.Range> modifiers = new LinkedHashMap<>();
            kinds.forEach((kind, range) -> {
                ModifierKind.Range resolved = range != null ? range : kind.getRange();
                if (resolved != null) modifiers.put(kind, resolved);
                else if (needsRanges) throw new IllegalStateException(
                    "a number of the spec depends on " + kind
                        + " but the kind has no range. Set a range with ModifierKind.Builder.range()"
                        + " or ProcessingSpec.Builder.range()");
            });
            return new ProcessingSpec(this, Collections.unmodifiableMap(modifiers));
        }
    }
}
