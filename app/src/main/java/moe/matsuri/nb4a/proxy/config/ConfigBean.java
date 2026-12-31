package moe.matsuri.nb4a.proxy.config;


import com.esotericsoftware.kryo.io.ByteBufferInput;
import com.esotericsoftware.kryo.io.ByteBufferOutput;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;


import io.nekohasekai.sagernet.fmt.internal.InternalBean;
import moe.matsuri.nb4a.utils.JavaUtil;

public class ConfigBean extends InternalBean {

    public static final String MASQUE_CLIENT = "masque-client";

    public Integer type; // 0 为完整配置，1 为单个出站或端点
    public String config;

    @Override
    public void initializeDefaultValues() {
        super.initializeDefaultValues();
        if (type == null) type = 0;
        if (config == null) config = "";
    }

    // 仅处理已知的单出站。老数据里的 serverAddress 可能是占位地址，端点以出站本身为准。
    public JsonObject nodeOutbound() {
        if (type == null || type != 1 || config == null) return null;
        try {
            JsonObject node = JsonParser.parseString(config).getAsJsonObject();
            JsonElement protocol = node.get("type");
            if (protocol != null && protocol.isJsonPrimitive()) {
                String kind = protocol.getAsString();
                if ("shadowsocks".equals(kind) || "hysteria2".equals(kind) || MASQUE_CLIENT.equals(kind)) return node;
            }
        } catch (RuntimeException ignored) {
            // 自定义配置可能还没填完。比较时保留原文，校验留给构建。
        }
        return null;
    }

    private String configForComparison() {
        JsonObject node = nodeOutbound();
        if (node == null) return config;
        // 构建时只替换最外层的 tag，嵌套字段、路由引用和完整配置仍参与比较。
        node.remove("tag");
        return node.toString();
    }

    @Override
    public void serialize(ByteBufferOutput output) {
        output.writeInt(0);
        super.serialize(output);
        output.writeInt(type);
        output.writeString(isSerializingForComparison() ? configForComparison() : config);
    }

    @Override
    public void deserialize(ByteBufferInput input) {
        int version = input.readInt();
        super.deserialize(input);
        type = input.readInt();
        config = input.readString();
    }

    @Override
    public String displayName() {
        if (JavaUtil.isNotBlank(name)) {
            return name;
        } else {
            // 只按 config 取哈希：hashCode() 每次都要整份 Kryo 序列化，且改自定义
            // JSON 等无关字段也会改名
            return "Custom " + Math.abs((config == null ? "" : config).hashCode());
        }
    }

    public String displayType() {
        if (type != null && type == 1 && JavaUtil.isNotBlank(config)) {
            try {
                JsonObject json = JavaUtil.gson.fromJson(config, JsonObject.class);
                if (json != null && json.has("type")) {
                    return json.get("type").getAsString() + " (sing-box)";
                }
            } catch (Exception ignored) {
            }
        }
        return type != null && type == 0 ? "sing-box config" : "sing-box outbound";
    }

}
