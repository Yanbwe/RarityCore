package org.yanbwe.raritycore.nbtmatching;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NumericTag;
import net.minecraft.nbt.Tag;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.List;

/**
 * 范围匹配条件
 * 检查数值类型的NBT标签是否在指定范围内
 */
public class RangeCondition extends NbtCondition {
    private final Number minValue;
    private final Number maxValue;
    
    public RangeCondition(String path, Number min, Number max) {
        super(path, MatchType.RANGE);
        this.minValue = min;
        this.maxValue = max;
    }
    
    public RangeCondition(String path, Number min, Number max, String description) {
        super(path, MatchType.RANGE, description);
        this.minValue = min;
        this.maxValue = max;
    }
    
    @Override
    public boolean matches(CompoundTag nbt) {
        // 检查是否使用通配符
        if (NbtPathResolver.containsWildcard(path)) {
            return matchesWildcard(nbt);
        }
        
        Tag tag = NbtPathResolver.resolve(nbt, path);
        if (tag == null) {
            return false;
        }
        
        return isInRange(tag, minValue, maxValue);
    }
    
    /**
     * 处理通配符路径的范围匹配
     * @param nbt NBT标签
     * @return 是否匹配成功
     */
    private boolean matchesWildcard(CompoundTag nbt) {
        List<Tag> results = NbtPathResolver.resolveWildcardPath(nbt, path);
        if (results.isEmpty()) {
            return false;
        }
        
        // 对于通配符，采用"任意匹配"策略：只要有一个元素在范围内即返回true
        for (Tag result : results) {
            if (isInRange(result, minValue, maxValue)) {
                return true;
            }
        }
        
        return false;
    }
    
    private boolean isInRange(Tag tag, Number min, Number max) {
        if (!(tag instanceof NumericTag numericTag) || min == null || max == null) {
            return false;
        }

        Number value = numericTag.getAsNumber();
        BigDecimal exactValue = toExactDecimal(value);
        BigDecimal exactMin = toExactDecimal(min);
        BigDecimal exactMax = toExactDecimal(max);

        // NaN、无穷大或非数字文本无法用 BigDecimal 表示；回退到 double 比较，
        // 其中 NaN 的任何比较都为 false。
        if (exactValue == null || exactMin == null || exactMax == null) {
            double doubleValue = value.doubleValue();
            double doubleMin = min.doubleValue();
            double doubleMax = max.doubleValue();
            return !Double.isNaN(doubleValue) && !Double.isNaN(doubleMin) && !Double.isNaN(doubleMax)
                && doubleValue >= doubleMin && doubleValue <= doubleMax;
        }

        // 整数和浮点数都用精确十进制比较：Long 标签不会因转成 double 而丢失低位，
        // Float 标签的 0.1f 也不会因为二进制放大而越出 [0.1, 0.1]。
        return exactValue.compareTo(exactMin) >= 0 && exactValue.compareTo(exactMax) <= 0;
    }

    private static BigDecimal toExactDecimal(Number number) {
        if (number == null) {
            return null;
        }
        if (number instanceof BigDecimal decimal) {
            return decimal;
        }
        if (number instanceof BigInteger integer) {
            return new BigDecimal(integer);
        }
        if (number instanceof Byte || number instanceof Short
                || number instanceof Integer || number instanceof Long) {
            return BigDecimal.valueOf(number.longValue());
        }
        if (number instanceof Float || number instanceof Double) {
            if (!Double.isFinite(number.doubleValue())) {
                return null;
            }
            // Float.toString / Double.toString 给出能还原该值的最短十进制表示，
            // 与 JSON 配置中书写 0.1 的语义一致。
            return new BigDecimal(number.toString());
        }
        try {
            // Gson 的 LazilyParsedNumber 等：直接按原始十进制文本解析，避免经过 double。
            return new BigDecimal(number.toString());
        } catch (NumberFormatException e) {
            return null;
        }
    }
    
    public Number getMinValue() {
        return minValue;
    }
    
    public Number getMaxValue() {
        return maxValue;
    }
}
