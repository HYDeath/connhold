package io.github.hydeath.connhold.mixin;

import io.github.hydeath.connhold.transport.LoopbackBridge;
import net.minecraft.network.Connection;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

import java.net.InetSocketAddress;

/**
 * 在 {@code Connection.connect} 入口将连接重定向到本机回环传输桥，
 * 保留原始服务端地址、VirtualHost 握手与加密上下文，同时隔离物理 TCP 重置。
 */
@Mixin(Connection.class)
public abstract class ConnectionConnectMixin {

	@ModifyVariable(method = "connect", at = @At("HEAD"), argsOnly = true, ordinal = 0)
	private static InetSocketAddress connhold$redirectConnect(InetSocketAddress realAddress) {
		return LoopbackBridge.interceptConnect(realAddress);
	}
}
