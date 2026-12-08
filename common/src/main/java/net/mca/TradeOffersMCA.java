package net.mca;

import com.google.common.collect.ImmutableMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import net.mca.item.ItemsMCA;
import net.minecraft.block.Block;
import net.minecraft.entity.Entity;
import net.minecraft.item.Item;
import net.minecraft.item.ItemConvertible;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.util.math.random.Random;
import net.minecraft.village.TradeOffer;
import net.minecraft.village.TradeOffers;
import net.minecraft.village.VillagerProfession;

import java.util.Map;

public class TradeOffersMCA {
    public static Map<VillagerProfession, Int2ObjectMap<TradeOffers.Factory[]>> createTradeMap() {
        // chs.62：条目变多了，用 builder 组装（ImmutableMap.of 最多 5 对）
        ImmutableMap.Builder<VillagerProfession, Int2ObjectMap<TradeOffers.Factory[]>> builder = ImmutableMap.builder();

        builder.put(ProfessionsMCA.ADVENTURER.get(), levels(1, new TradeOffers.Factory[]{
                new SellItemFactory(Items.SLIME_BALL, 1, 1, 16, 1),
                new SellItemFactory(Items.LEATHER_HORSE_ARMOR, 3, 1, 4, 10),
                new SellItemFactory(Items.SADDLE, 4, 1, 3, 5),
                new SellItemFactory(Items.IRON_HORSE_ARMOR, 5, 1, 2, 20),
                new SellItemFactory(Items.DIAMOND, 10, 1, 8, 20),
                new SellItemFactory(Items.GOLDEN_HORSE_ARMOR, 10, 1, 3, 30),
                new SellItemFactory(Items.GOLDEN_APPLE, 5, 1, 8, 30),
                new SellItemFactory(Items.DIAMOND_HORSE_ARMOR, 15, 1, 1, 30),
                new SellItemFactory(Items.ENCHANTED_GOLDEN_APPLE, 32, 1, 3, 50),
                new BuyForOneEmeraldFactory(Items.BREAD, 10, 10, 30)
        }));

        builder.put(ProfessionsMCA.CULTIST.get(), levels(1, new TradeOffers.Factory[]{
                new SellItemFactory(ItemsMCA.SIRBEN_BABY_BOY.get(), 5, 1, 1, 1),
                new SellItemFactory(ItemsMCA.SIRBEN_BABY_GIRL.get(), 5, 1, 1, 1),
                new BuyForOneEmeraldFactory(ItemsMCA.BABY_BOY.get(), 1, 1, 1),
                new BuyForOneEmeraldFactory(ItemsMCA.BABY_GIRL.get(), 1, 1, 1),
                new SellItemFactory(ItemsMCA.BOOK_CULT_0.get(), 1, 1, 1, 1),
                new SellItemFactory(ItemsMCA.BOOK_CULT_1.get(), 1, 1, 1, 1),
                new SellItemFactory(ItemsMCA.BOOK_CULT_2.get(), 1, 1, 1, 1),
                new SellItemFactory(ItemsMCA.BOOK_DEATH.get(), 1, 1, 1, 1),
                new SellItemFactory(ItemsMCA.BOOK_INFECTION.get(), 1, 1, 1, 1),
                new SellItemFactory(ItemsMCA.BOOK_SUPPORTERS.get(), 1, 1, 1, 1)
        }));

        // chs.61：医生交易表（chs.44 新增职业原本没有交易）
        builder.put(ProfessionsMCA.DOCTOR.get(), levels(1, new TradeOffers.Factory[]{
                new SellItemFactory(Items.GOLDEN_APPLE, 4, 1, 6, 15),
                new SellItemFactory(Items.HONEY_BOTTLE, 1, 2, 12, 3),
                new SellItemFactory(Items.GLISTERING_MELON_SLICE, 2, 1, 8, 5),
                new BuyForOneEmeraldFactory(Items.ROTTEN_FLESH, 12, 16, 2),
                new BuyForOneEmeraldFactory(Items.SPIDER_EYE, 6, 12, 4)
        }, 2, new TradeOffers.Factory[]{
                new SellItemFactory(Items.GOLDEN_APPLE, 3, 1, 8, 20)
        }, 3, new TradeOffers.Factory[]{
                new SellItemFactory(Items.ENCHANTED_GOLDEN_APPLE, 24, 1, 2, 40)
        }));

        // ———— chs.62：按 VillagersPlus 的公开设计重写的 5 个职业交易表 ————

        // 园艺师：买卖花草、树苗、骨粉
        builder.put(ProfessionsMCA.HORTICULTURIST.get(), levels(1, new TradeOffers.Factory[]{
                        new SellItemFactory(Items.POPPY, 2, 1, 12, 2),
                        new SellItemFactory(Items.OXEYE_DAISY, 2, 1, 12, 2),
                        new SellItemFactory(Items.CORNFLOWER, 2, 1, 12, 2),
                        new BuyForOneEmeraldFactory(Items.WHEAT_SEEDS, 4, 16, 1)
                },
                2, new TradeOffers.Factory[]{
                        new SellItemFactory(Items.OAK_LEAVES, 2, 4, 12, 4),
                        new BuyForOneEmeraldFactory(Items.GRASS, 4, 16, 2),
                        new BuyForOneEmeraldFactory(Items.FERN, 2, 16, 2)
                },
                3, new TradeOffers.Factory[]{
                        new SellItemFactory(Items.FLOWER_POT, 5, 1, 8, 8),
                        new BuyForOneEmeraldFactory(Items.OAK_SAPLING, 1, 12, 4)
                },
                5, new TradeOffers.Factory[]{
                        new SellItemFactory(Items.WITHER_ROSE, 8, 1, 4, 30),
                        new BuyForOneEmeraldFactory(Items.BONE_MEAL, 4, 16, 5)
                }));

        // 海洋学家：珊瑚、海草、水生生物
        builder.put(ProfessionsMCA.OCEANOGRAPHER.get(), levels(1, new TradeOffers.Factory[]{
                        new SellItemFactory(Items.SEA_PICKLE, 3, 1, 8, 4),
                        new SellItemFactory(Items.WATER_BUCKET, 5, 1, 4, 10),
                        new BuyForOneEmeraldFactory(Items.SEAGRASS, 4, 16, 1),
                        new BuyForOneEmeraldFactory(Items.KELP, 8, 16, 2)
                },
                2, new TradeOffers.Factory[]{
                        new SellItemFactory(Items.TUBE_CORAL, 3, 1, 8, 6),
                        new SellItemFactory(Items.BRAIN_CORAL, 3, 1, 8, 6)
                },
                3, new TradeOffers.Factory[]{
                        new SellItemFactory(Items.TUBE_CORAL_FAN, 3, 1, 8, 8),
                        new SellItemFactory(Items.BRAIN_CORAL_FAN, 3, 1, 8, 8)
                },
                5, new TradeOffers.Factory[]{
                        new SellItemFactory(Items.NAUTILUS_SHELL, 6, 1, 4, 30),
                        new SellItemFactory(Items.SPONGE, 8, 1, 4, 30)
                }));

        // 炼金术士：药水原料、玻璃瓶
        builder.put(ProfessionsMCA.ALCHEMIST.get(), levels(1, new TradeOffers.Factory[]{
                        new SellItemFactory(Items.SUGAR, 3, 1, 8, 3),
                        new SellItemFactory(Items.RED_MUSHROOM, 3, 1, 8, 3),
                        new BuyForOneEmeraldFactory(Items.GLASS_BOTTLE, 3, 16, 1)
                },
                2, new TradeOffers.Factory[]{
                        new SellItemFactory(Items.MAGMA_CREAM, 4, 1, 8, 8),
                        new SellItemFactory(Items.PUFFERFISH, 5, 1, 6, 10)
                },
                3, new TradeOffers.Factory[]{
                        new SellItemFactory(Items.BLAZE_POWDER, 5, 1, 8, 15),
                        new SellItemFactory(Items.GHAST_TEAR, 5, 1, 6, 20),
                        new BuyForOneEmeraldFactory(Items.GUNPOWDER, 3, 16, 3)
                },
                5, new TradeOffers.Factory[]{
                        new SellItemFactory(Items.DRAGON_BREATH, 8, 1, 4, 40)
                }));

        // 秘术师：紫水晶、灵魂火、蜡烛
        builder.put(ProfessionsMCA.OCCULTIST.get(), levels(1, new TradeOffers.Factory[]{
                        new SellItemFactory(Items.AMETHYST_SHARD, 2, 1, 12, 4),
                        new BuyForOneEmeraldFactory(Items.GLOW_INK_SAC, 1, 12, 3)
                },
                2, new TradeOffers.Factory[]{
                        new SellItemFactory(Items.SOUL_LANTERN, 4, 1, 8, 8),
                        new SellItemFactory(Items.SOUL_TORCH, 2, 1, 8, 4),
                        new BuyForOneEmeraldFactory(Items.SOUL_SAND, 2, 16, 3)
                },
                3, new TradeOffers.Factory[]{
                        new SellItemFactory(Items.CANDLE, 4, 2, 12, 6)
                },
                5, new TradeOffers.Factory[]{
                        new SellItemFactory(Items.EXPERIENCE_BOTTLE, 3, 1, 12, 20)
                }));

        // 矿工：煤炭、矿石、照明
        builder.put(ProfessionsMCA.MINER.get(), levels(1, new TradeOffers.Factory[]{
                        new BuyForOneEmeraldFactory(Items.COAL, 15, 16, 2),
                        new BuyForOneEmeraldFactory(Items.COBBLESTONE, 20, 16, 1),
                        new SellItemFactory(Items.TORCH, 1, 8, 12, 2)
                },
                2, new TradeOffers.Factory[]{
                        new BuyForOneEmeraldFactory(Items.RAW_IRON, 4, 16, 4),
                        new SellItemFactory(Items.LANTERN, 3, 1, 8, 8),
                        new SellItemFactory(Items.MINECART, 4, 1, 4, 10)
                },
                3, new TradeOffers.Factory[]{
                        new BuyForOneEmeraldFactory(Items.RAW_COPPER, 6, 16, 6),
                        new SellItemFactory(Items.IRON_PICKAXE, 9, 1, 4, 20)
                },
                5, new TradeOffers.Factory[]{
                        new SellItemFactory(Items.DIAMOND, 10, 1, 4, 40),
                        new SellItemFactory(Items.DIAMOND_PICKAXE, 32, 1, 2, 60)
                }));

        return builder.build();
    }

    /** 便于写多等级的表格：给出 1 级交易，其余等级按参数补齐，没给的就是空。 */
    private static Int2ObjectMap<TradeOffers.Factory[]> levels(int level, TradeOffers.Factory[] trades, Object... moreLevels) {
        Int2ObjectMap<TradeOffers.Factory[]> map = new Int2ObjectOpenHashMap<>();
        map.put(level, trades);
        for (int i = 0; i + 1 < moreLevels.length; i += 2) {
            map.put((Integer) moreLevels[i], (TradeOffers.Factory[]) moreLevels[i + 1]);
        }
        for (int l = 1; l <= 5; l++) {
            map.putIfAbsent(l, new TradeOffers.Factory[0]);
        }
        return map;
    }

    public static void bootstrap() {
        TradeOffers.PROFESSION_TO_LEVELED_TRADE.putAll(createTradeMap());
    }


    static class BuyForOneEmeraldFactory implements TradeOffers.Factory {
        private final Item buy;
        private final int price;
        private final int maxUses;
        private final int experience;
        private final float multiplier;

        public BuyForOneEmeraldFactory(ItemConvertible item, int price, int maxUses, int experience) {
            this.buy = item.asItem();
            this.price = price;
            this.maxUses = maxUses;
            this.experience = experience;
            this.multiplier = 0.05f;
        }

        @Override
        public TradeOffer create(Entity entity, Random random) {
            ItemStack itemStack = new ItemStack(this.buy, this.price);
            return new TradeOffer(itemStack, new ItemStack(Items.EMERALD), this.maxUses, this.experience, this.multiplier);
        }
    }

    static class SellItemFactory implements TradeOffers.Factory {
        private final ItemStack sell;
        private final int price;
        private final int count;
        private final int maxUses;
        private final int experience;
        private final float multiplier;

        public SellItemFactory(Block block, int price, int count, int maxUses, int experience) {
            this(new ItemStack(block), price, count, maxUses, experience);
        }

        public SellItemFactory(Item item, int price, int count, int maxUses, int experience) {
            this(new ItemStack(item), price, count, maxUses, experience);
        }

        public SellItemFactory(ItemStack stack, int price, int count, int maxUses, int experience) {
            this(stack, price, count, maxUses, experience, 0.05f);
        }

        public SellItemFactory(ItemStack stack, int price, int count, int maxUses, int experience, float multiplier) {
            this.sell = stack;
            this.price = price;
            this.count = count;
            this.maxUses = maxUses;
            this.experience = experience;
            this.multiplier = multiplier;
        }

        @Override
        public TradeOffer create(Entity entity, Random random) {
            return new TradeOffer(new ItemStack(Items.EMERALD, this.price), new ItemStack(this.sell.getItem(), this.count), this.maxUses, this.experience, this.multiplier);
        }
    }
}
