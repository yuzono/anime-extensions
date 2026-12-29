package eu.kanade.tachiyomi.animeextension.en.reanime

import kotlin.experimental.xor

/**
 * The wasm module of a flixcloud embed page. Its functions are always `_s` (store the seed), `_r`
 * (combine the key parts) and `_c` (make the playlist key), but `_r` scrambles each byte with
 * operations picked at random on every page load, so it has to be run.
 */
class FlixCloudWasm(module: ByteArray) {

    private val combineCode: ByteArray

    /** `_c` XORs the two halves of the module's only data segment. */
    val playlistKey: ByteArray

    init {
        val reader = Reader(module, HEADER_SIZE)
        var code: ByteArray? = null
        var data: ByteArray? = null
        while (reader.position < module.size) {
            val id = reader.byte()
            val section = reader.bytes(reader.unsigned())
            when (id) {
                SECTION_CODE -> code = Reader(section).run {
                    unsigned() // function count
                    bytes(unsigned()) // _s
                    bytes(unsigned())
                }
                SECTION_DATA -> data = section.takeLast(KEY_SIZE * 2).toByteArray()
            }
        }
        combineCode = checkNotNull(code) { "No code in the wasm module" }
        val halves = checkNotNull(data) { "No data in the wasm module" }
        check(halves.size == KEY_SIZE * 2) { "Unexpected wasm data size" }
        playlistKey = ByteArray(KEY_SIZE) { halves[it] xor halves[it + KEY_SIZE] }
    }

    /** Runs `_r(first, second, third, output, size)` after `_s(seed)` and returns the output. */
    fun combineKey(first: ByteArray, second: ByteArray, third: ByteArray, seed: Int): ByteArray {
        val size = first.size
        check(second.size == size && third.size == size) { "Key parts differ in size" }
        val memory = first + second + third + ByteArray(size)
        val output = size * 3

        val code = Reader(combineCode)
        var localCount = PARAMETER_COUNT
        repeat(code.unsigned()) {
            localCount += code.unsigned()
            code.byte() // type
        }
        val locals = intArrayOf(0, size, size * 2, output, size).copyOf(localCount)
        val stack = ArrayDeque<Int>()
        var loopStart = 0

        // The function is a single loop: `br_if` leaves it and `br` repeats it
        repeat(MAX_STEPS) {
            when (val opcode = code.byte()) {
                0x02 -> code.byte() // block
                0x03 -> { // loop
                    code.byte()
                    loopStart = code.position
                }
                0x0C -> code.position = loopStart // br
                0x0D -> { // br_if
                    code.unsigned()
                    if (stack.removeLast() != 0) return memory.copyOfRange(output, output + size)
                }
                0x20 -> stack.addLast(locals[code.unsigned()]) // local.get
                0x21 -> locals[code.unsigned()] = stack.removeLast() // local.set
                0x23 -> { // global.get, the seed is the only global
                    code.unsigned()
                    stack.addLast(seed)
                }
                0x2D -> { // i32.load8_u
                    code.unsigned() // alignment
                    stack.addLast(memory[stack.removeLast() + code.unsigned()].toInt() and 0xFF)
                }
                0x3A -> { // i32.store8
                    code.unsigned() // alignment
                    val value = stack.removeLast()
                    memory[stack.removeLast() + code.unsigned()] = value.toByte()
                }
                0x41 -> stack.addLast(code.signed()) // i32.const
                else -> {
                    val right = stack.removeLast()
                    val left = stack.removeLast()
                    stack.addLast(calculate(opcode, left, right))
                }
            }
        }
        error("The wasm function didn't finish")
    }

    private fun calculate(opcode: Int, left: Int, right: Int): Int = when (opcode) {
        0x4F -> if (left.toUInt() >= right.toUInt()) 1 else 0 // i32.ge_u
        0x6A -> left + right
        0x6B -> left - right
        0x6C -> left * right
        0x71 -> left and right
        0x72 -> left or right
        0x73 -> left xor right
        0x74 -> left shl right
        0x76 -> left ushr right // i32.shr_u
        else -> error("Unknown wasm opcode $opcode")
    }

    private class Reader(private val source: ByteArray, var position: Int = 0) {
        fun byte(): Int = source[position++].toInt() and 0xFF

        fun bytes(size: Int): ByteArray = source.copyOfRange(position, position + size).also { position += size }

        fun unsigned(): Int = leb128(signed = false)

        fun signed(): Int = leb128(signed = true)

        private fun leb128(signed: Boolean): Int {
            var value = 0
            var shift = 0
            var next: Int
            do {
                next = byte()
                value = value or ((next and 0x7F) shl shift)
                shift += 7
            } while (next and 0x80 != 0)
            return if (signed && shift < 32 && next and 0x40 != 0) value or (-1 shl shift) else value
        }
    }

    private companion object {
        private const val HEADER_SIZE = 8
        private const val SECTION_CODE = 10
        private const val SECTION_DATA = 11
        private const val KEY_SIZE = 32
        private const val PARAMETER_COUNT = 5
        private const val MAX_STEPS = 100_000
    }
}
