package org.yanbwe.raritycore.network;

/**
 * 网络相关常量类
 * 定义所有网络通信相关的常量值
 */
public class NetworkConstants {
    
    // 协议版本号
    // 1.3.0：全量/增量包携带服务端会话 epoch 与 long revision；全量携带权威 noRarityDefault，
    //        新增 C2S 全量请求包。旧版客户端无法解码，必须提升版本阻止混连。
    public static final String PROTOCOL_VERSION = "1.3.0";
    
    // 网络通道名称
    public static final String RARITY_SYNC_CHANNEL = "rarity_sync";
    public static final String INCREMENTAL_SYNC_CHANNEL = "incremental_sync";
    public static final String FULL_SYNC_REQUEST_CHANNEL = "rarity_sync_request";
    public static final String NBT_SYNC_CHANNEL = "nbt_sync";
    public static final String EDIT_MODE_REQUEST_CHANNEL = "edit_mode_request";
}
