package net.nullcoil.nidalib.util;

import net.minecraft.core.registries.Registries;
import net.minecraft.tags.TagKey;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.Block;
import net.nullcoil.nidalib.Nidalib;

public class ModTags {
    public static class Blocks {
        public static final TagKey<Block> SLIPPERY;

        static {
            SLIPPERY = tag("slippery");
        }

        private static TagKey<Block> tag(String name) {
            return TagKey.create(Registries.BLOCK, Nidalib.id(name));
        }
    }

    public static class Items {
        public static final TagKey<Item> SLIPPERY;
        static {
            SLIPPERY = tag("slippery");
        }
        private static TagKey<Item> tag(String name) {
            return TagKey.create(Registries.ITEM, Nidalib.id(name));
        }
    }
}
