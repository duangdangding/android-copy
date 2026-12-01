package com.clipditto.app.sync

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * PC 端（copy-pc）互传文件的 X-Enc 流加解密（XOR，加解密同一运算）。
 *
 * 与 PC 端 lan.rs 的 xor_crypt_at / keystream_block 逐字节对齐：
 * - 密钥流块 = Rust DefaultHasher（SipHash-1-3，k0=k1=0）顺序哈希三项：
 *   配对码（UTF-8 字节 + 0xFF 终止符，Rust str 的 Hash 编码）、
 *   nonce（u64 小端 8 字节）、块序号（usize 按 u64 小端 8 字节），
 *   哈希结果的 8 字节小端与数据按 8 字节块 XOR。
 * - 流式解密必须按 8 字节块全局对齐：每次调用都从 8 对齐的全局偏移开始
 *   （调用方用 carry 缓冲不足 8 字节的尾部）。
 * - 密钥 = 本机配对码（发送方持有本机配对码才会加密，见 PC 端协议）。
 *
 * 注意：该算法是 PC 端为免依赖自研的轻量方案（非密码学强度），
 * 且 Rust DefaultHasher 算法属其实现细节，PC 端若换哈希算法这里必须同步。
 */
object XorTransferCipher {

    /**
     * 对 [data] 的 [off, off+len) 区间原地 XOR。[chunkBase] 为该区间起始处的
     * 全局 8 字节块序号；[len] 必须是 8 的倍数，除非是文件结尾的最后一块。
     */
    fun cryptAt(
        key: String, nonce: Long, chunkBase: Long,
        data: ByteArray, off: Int = 0, len: Int = data.size - off
    ) {
        val keyBytes = key.toByteArray(Charsets.UTF_8)
        var i = 0
        var block = chunkBase
        while (i < len) {
            val ks = keystreamBlock(keyBytes, nonce, block)
            val n = minOf(8, len - i)
            for (j in 0 until n) {
                data[off + i + j] = (data[off + i + j].toInt() xor ks[j].toInt()).toByte()
            }
            i += n
            block++
        }
    }

    /** 密钥流块：SipHash-1-3(key字节 ++ 0xFF ++ le64(nonce) ++ le64(idx)) 的 8 字节小端 */
    private fun keystreamBlock(keyBytes: ByteArray, nonce: Long, idx: Long): ByteArray {
        val msg = ByteBuffer.allocate(keyBytes.size + 1 + 8 + 8).order(ByteOrder.LITTLE_ENDIAN)
        msg.put(keyBytes)
        msg.put(0xFF.toByte())
        msg.putLong(nonce)
        msg.putLong(idx)
        val h = sipHash13(msg.array())
        return ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(h).array()
    }

    /** SipHash-1-3（k0=k1=0），输出与 Rust DefaultHasher::new() 一致（已对拍验证） */
    private fun sipHash13(data: ByteArray): Long {
        var v0 = 0x736f6d6570736575L
        var v1 = 0x646f72616e646f6dL
        var v2 = 0x6c7967656e657261L
        var v3 = 0x7465646279746573L

        fun sipRound() {
            v0 += v1; v1 = v1.rotateLeft(13); v1 = v1 xor v0; v0 = v0.rotateLeft(32)
            v2 += v3; v3 = v3.rotateLeft(16); v3 = v3 xor v2
            v0 += v3; v3 = v3.rotateLeft(21); v3 = v3 xor v0
            v2 += v1; v1 = v1.rotateLeft(17); v1 = v1 xor v2; v2 = v2.rotateLeft(32)
        }

        var i = 0
        while (i + 8 <= data.size) {
            val m = ByteBuffer.wrap(data, i, 8).order(ByteOrder.LITTLE_ENDIAN).long
            v3 = v3 xor m
            sipRound()
            v0 = v0 xor m
            i += 8
        }
        // 尾块：剩余字节 + （总长 & 0xff）<< 56
        var b = (data.size.toLong() and 0xff) shl 56
        for (j in i until data.size) {
            b = b or ((data[j].toLong() and 0xff) shl (8 * (j - i)))
        }
        v3 = v3 xor b
        sipRound()
        v0 = v0 xor b
        v2 = v2 xor 0xff
        sipRound()
        sipRound()
        sipRound()
        return v0 xor v1 xor v2 xor v3
    }
}
