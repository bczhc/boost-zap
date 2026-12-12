package com.example.template

/**
 * International Morse Code helpers shared by the Morse input screen.
 *
 * The firmware performs the actual text -> code conversion and keying; this
 * table is only used for the on-screen preview and input sanitising.
 */
object MorseCodec {

    private val TABLE: Map<Char, String> = mapOf(
        'A' to ".-", 'B' to "-...", 'C' to "-.-.", 'D' to "-..", 'E' to ".",
        'F' to "..-.", 'G' to "--.", 'H' to "....", 'I' to "..", 'J' to ".---",
        'K' to "-.-", 'L' to ".-..", 'M' to "--", 'N' to "-.", 'O' to "---",
        'P' to ".--.", 'Q' to "--.-", 'R' to ".-.", 'S' to "...", 'T' to "-",
        'U' to "..-", 'V' to "...-", 'W' to ".--", 'X' to "-..-", 'Y' to "-.--",
        'Z' to "--..",
        '0' to "-----", '1' to ".----", '2' to "..---", '3' to "...--", '4' to "....-",
        '5' to ".....", '6' to "-....", '7' to "--...", '8' to "---..", '9' to "----.",
        '.' to ".-.-.-", ',' to "--..--", '?' to "..--..", '\'' to ".----.",
        '!' to "-.-.--", '(' to "-.--.", ')' to "-.--.-", '&' to ".-...",
        ':' to "---...", ';' to "-.-.-.", '=' to "-...-", '+' to ".-.-.",
        '-' to "-....-", '_' to "..--.-", '"' to ".-..-.", '$' to "...-..-",
        '@' to ".--.-.",
    )

    /** Keeps only characters the firmware can encode; whitespace and `/` become word gaps. */
    fun sanitize(text: String): String {
        val out = StringBuilder()
        for (raw in text) {
            when {
                raw == '\n' || raw == '\r' || raw == '\t' -> out.append(' ')
                raw == ' ' || raw == '/' -> out.append(raw)
                TABLE.containsKey(raw.uppercaseChar()) -> out.append(raw.uppercaseChar())
            }
        }
        return out.toString()
    }

    /** Renders the same `.` `-` ` ` `/` code string sent to the firmware. */
    fun encode(text: String): String {
        val out = StringBuilder()
        var pendingGap: Char? = null
        for (raw in text) {
            if (raw.isWhitespace() || raw == '/') {
                pendingGap = '/'
                continue
            }
            val tokens = TABLE[raw.uppercaseChar()] ?: continue
            if (out.isNotEmpty()) {
                out.append(pendingGap ?: ' ')
            }
            out.append(tokens)
            pendingGap = ' '
        }
        return out.toString()
    }
}
