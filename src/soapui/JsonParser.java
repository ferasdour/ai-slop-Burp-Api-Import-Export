package soapui;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Minimal JSON parser used by the Postman importer. It intentionally has no
 * external dependencies so the extension stays a single self-contained jar.
 *
 * Values are returned as {@link Map}, {@link List}, {@link String},
 * {@link Long}, {@link Double}, {@link Boolean}, or {@code null}.
 */
public final class JsonParser
{
    private static final int MAX_DEPTH = 512;

    private final String text;
    private int position;
    private int line = 1;
    private int column = 1;
    private int depth;

    private JsonParser(String text)
    {
        this.text = text == null ? "" : text;
    }

    public static Object parse(String text)
    {
        JsonParser parser = new JsonParser(text);
        parser.skipBom();
        parser.skipWhitespace();
        Object value = parser.parseValue();
        parser.skipWhitespace();
        if (!parser.atEnd())
        {
            throw parser.error("Unexpected trailing content");
        }
        return value;
    }

    private Object parseValue()
    {
        if (atEnd())
        {
            throw error("Expected a JSON value");
        }
        if (depth >= MAX_DEPTH)
        {
            throw error("JSON nesting is too deep");
        }

        depth++;
        try
        {
            char c = peek();
            return switch (c)
            {
                case '{' -> parseObject();
                case '[' -> parseArray();
                case '"' -> parseString();
                case 't' -> parseLiteral("true", Boolean.TRUE);
                case 'f' -> parseLiteral("false", Boolean.FALSE);
                case 'n' -> parseLiteral("null", null);
                default ->
                {
                    if (c == '-' || (c >= '0' && c <= '9'))
                    {
                        yield parseNumber();
                    }
                    throw error("Unexpected character '" + c + "'");
                }
            };
        }
        finally
        {
            depth--;
        }
    }

    private Map<String, Object> parseObject()
    {
        expect('{');
        Map<String, Object> object = new LinkedHashMap<>();
        skipWhitespace();
        if (consume('}'))
        {
            return object;
        }

        while (true)
        {
            skipWhitespace();
            if (atEnd() || peek() != '"')
            {
                throw error("Expected an object key");
            }
            String key = parseString();
            skipWhitespace();
            expect(':');
            skipWhitespace();
            object.put(key, parseValue());
            skipWhitespace();

            if (consume('}'))
            {
                return object;
            }
            expect(',');
        }
    }

    private List<Object> parseArray()
    {
        expect('[');
        List<Object> array = new ArrayList<>();
        skipWhitespace();
        if (consume(']'))
        {
            return array;
        }

        while (true)
        {
            skipWhitespace();
            array.add(parseValue());
            skipWhitespace();

            if (consume(']'))
            {
                return array;
            }
            expect(',');
        }
    }

    private String parseString()
    {
        expect('"');
        StringBuilder value = new StringBuilder();
        while (!atEnd())
        {
            char c = next();
            if (c == '"')
            {
                return value.toString();
            }
            if (c == '\\')
            {
                if (atEnd())
                {
                    throw error("Unterminated escape sequence");
                }
                char escape = next();
                switch (escape)
                {
                    case '"' -> value.append('"');
                    case '\\' -> value.append('\\');
                    case '/' -> value.append('/');
                    case 'b' -> value.append('\b');
                    case 'f' -> value.append('\f');
                    case 'n' -> value.append('\n');
                    case 'r' -> value.append('\r');
                    case 't' -> value.append('\t');
                    case 'u' -> value.append(parseUnicodeEscape());
                    default -> throw error("Invalid escape sequence \\" + escape);
                }
            }
            else if (c < 0x20)
            {
                throw error("Control character in string");
            }
            else
            {
                value.append(c);
            }
        }
        throw error("Unterminated string");
    }

    private char parseUnicodeEscape()
    {
        if (position + 4 > text.length())
        {
            throw error("Incomplete unicode escape");
        }
        int value = 0;
        for (int i = 0; i < 4; i++)
        {
            char c = next();
            int digit = Character.digit(c, 16);
            if (digit < 0)
            {
                throw error("Invalid unicode escape digit '" + c + "'");
            }
            value = (value << 4) | digit;
        }
        return (char) value;
    }

    private Object parseNumber()
    {
        int start = position;
        if (consume('-'))
        {
            // Sign consumed.
        }

        if (atEnd())
        {
            throw error("Incomplete number");
        }
        if (consume('0'))
        {
            // Leading zero is only valid on its own.
        }
        else
        {
            requireDigit();
            while (!atEnd() && isDigit(peek()))
            {
                next();
            }
        }

        boolean floating = false;
        if (consume('.'))
        {
            floating = true;
            requireDigit();
            while (!atEnd() && isDigit(peek()))
            {
                next();
            }
        }

        if (consume('e') || consume('E'))
        {
            floating = true;
            if (!consume('+'))
            {
                consume('-');
            }
            requireDigit();
            while (!atEnd() && isDigit(peek()))
            {
                next();
            }
        }

        String raw = text.substring(start, position);
        try
        {
            if (!floating)
            {
                return Long.parseLong(raw);
            }
            double number = Double.parseDouble(raw);
            if (!Double.isFinite(number))
            {
                throw error("Number is out of range '" + raw + "'");
            }
            return number;
        }
        catch (NumberFormatException e)
        {
            throw error("Invalid number '" + raw + "'");
        }
    }

    private Object parseLiteral(String literal, Object value)
    {
        if (!text.startsWith(literal, position))
        {
            throw error("Expected '" + literal + "'");
        }
        for (int i = 0; i < literal.length(); i++)
        {
            next();
        }
        return value;
    }

    private void requireDigit()
    {
        if (atEnd() || !isDigit(peek()))
        {
            throw error("Expected a digit");
        }
    }

    private static boolean isDigit(char c)
    {
        return c >= '0' && c <= '9';
    }

    private void skipBom()
    {
        if (!atEnd() && peek() == '\uFEFF')
        {
            next();
        }
    }

    private void skipWhitespace()
    {
        while (!atEnd())
        {
            char c = peek();
            if (c == ' ' || c == '\t' || c == '\r' || c == '\n')
            {
                next();
            }
            else
            {
                break;
            }
        }
    }

    private void expect(char expected)
    {
        if (atEnd() || peek() != expected)
        {
            throw error("Expected '" + expected + "'");
        }
        next();
    }

    private boolean consume(char expected)
    {
        if (!atEnd() && peek() == expected)
        {
            next();
            return true;
        }
        return false;
    }

    private char peek()
    {
        return text.charAt(position);
    }

    private char next()
    {
        char c = text.charAt(position++);
        if (c == '\n')
        {
            line++;
            column = 1;
        }
        else
        {
            column++;
        }
        return c;
    }

    private boolean atEnd()
    {
        return position >= text.length();
    }

    private IllegalArgumentException error(String message)
    {
        return new IllegalArgumentException(
                message + " at line " + line + ", column " + column);
    }
}
