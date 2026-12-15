package io.github.hydeath.connhold.mixin;

import io.netty.channel.Channel;
import net.minecraft.network.Connection;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** 读取 Connection 内部的 netty Channel（Mojang 映射字段名 {@code channel}）。 */
@Mixin(Connection.class)
public interface ConnectionAccessor {
	@Accessor("channel")
	Channel connhold$getChannel();
}
