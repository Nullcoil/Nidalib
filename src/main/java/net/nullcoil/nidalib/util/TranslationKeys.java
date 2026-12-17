package net.nullcoil.nidalib.util;

public class TranslationKeys {
    public static final String CORRUPTION = Attributes.CORRUPTION;

    public static final class Attributes {
        public static final String CORRUPTION = "attribute.name.nidalib.corruption";

        private Attributes() {}
    }

    public static final class BlockTags {
        public static final String SLIPPERY = "tag.block.nidalib.slippery";

        private BlockTags() {}
    }

    public static final class Config {
        public static final Option BLEND_LEVELS = new Option("nidalib.config.blend_levels");
        public static final Option BLEND_WIDTH = new Option("nidalib.config.blend_width");
        public static final Option SHADER_BLEND = new Option("nidalib.config.shader_blend");
        public static final String SHADER_BLEND_DITHER = "nidalib.config.shader_blend.dither";
        public static final String SHADER_BLEND_PRE_BLEND = "nidalib.config.shader_blend.pre_blend";
        public static final String TITLE = "nidalib.config.title";

        private Config() {}
    }

    public static final class DeathMessages {
        public static final DeathMessage CORRUPTION = new DeathMessage("death.attack.nidalib.corruption");

        private DeathMessages() {}
    }

    public static final class ItemTags {
        public static final String SLIPPERY = "tag.item.nidalib.slippery";

        private ItemTags() {}
    }

    // player: died fighting or fleeing someone
    public static final class DeathMessage {
        public final String message;
        public final String player;

        private DeathMessage(String key) {
            this.message = key;
            this.player = key + ".player";
        }
    }

    public static final class Option {
        public final String label;
        public final String tooltip;

        private Option(String key) {
            this.label = key;
            this.tooltip = key + ".tooltip";
        }
    }
}
