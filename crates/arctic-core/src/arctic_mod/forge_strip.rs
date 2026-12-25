// Shared by arctic_mod.rs and build.rs (`include!`), so it names nothing from the crate.

/// What a Forge build of the Arctic Client leaves out of `mods/arctic-mod.jar`.
///
/// Only one Mixin can run in a legacy Forge game. The Forge 1.8.9 build bundles its own (Essential's
/// build of Sponge Mixin, MixinExtras), which is right for instances without another one. A mod that
/// provides Mixin itself and starts it from its coremod (MixinBooter, UniMixins: see
/// `mixin_provider`) calls into its own copy, so Arctic's must not be there at all: the jar then
/// goes in without it, and the Arctic Client's mixin config runs on the provider's Mixin.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
#[allow(dead_code)]
pub(crate) enum ForgeStrip {
    /// The whole jar, with Arctic's own Mixin.
    Nothing,
    /// Without Mixin and the libraries only Essential's Mixin build uses.
    Mixin,
    /// Without Mixin and MixinExtras: the provider ships MixinExtras as well.
    MixinAndExtras,
}

/// The entry that tells a Forge build which bundles Mixin from one that does not.
#[allow(dead_code)]
pub(crate) const FORGE_MIXIN_ENTRY: &str = "org/spongepowered/asm/launch/MixinBootstrap.class";

#[allow(dead_code)]
impl ForgeStrip {
    /// The variants that leave something out.
    pub(crate) const STRIPPED: [ForgeStrip; 2] = [ForgeStrip::Mixin, ForgeStrip::MixinAndExtras];

    /// True if the jar keeps the entry `name`.
    pub(crate) fn keeps(self, name: &str) -> bool {
        // Mixin, its services, and Essential's relocated Guava and compatibility classes (only
        // Essential's Mixin build uses them).
        const MIXIN: [&str; 3] = [
            "org/spongepowered/",
            "gg/essential/",
            "META-INF/services/org.spongepowered.",
        ];
        const EXTRAS: &str = "com/llamalad7/";
        match self {
            ForgeStrip::Nothing => true,
            ForgeStrip::Mixin => !MIXIN.iter().any(|prefix| name.starts_with(prefix)),
            ForgeStrip::MixinAndExtras => {
                ForgeStrip::Mixin.keeps(name) && !name.starts_with(EXTRAS)
            }
        }
    }

    /// Added to the build name in the jar's stamp, so a change of variant writes the jar again.
    pub(crate) fn suffix(self) -> &'static str {
        match self {
            ForgeStrip::Nothing => "",
            ForgeStrip::Mixin => "+no-mixin",
            ForgeStrip::MixinAndExtras => "+no-mixin-extras",
        }
    }
}
