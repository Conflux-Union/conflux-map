package cn.net.rms.confluxmap.api;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a parameter, return value, field, or record component that may be {@code null}.
 * Every other element in {@code cn.net.rms.confluxmap.api} is non-null unless annotated
 * with {@code @Nullable}.
 *
 * <p>The mod carries its own annotation instead of depending on a third-party library so
 * the published {@code :api} artifact remains dependency-free.
 */
@ApiStatus.Experimental
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({
    ElementType.METHOD,
    ElementType.PARAMETER,
    ElementType.FIELD,
    ElementType.RECORD_COMPONENT
})
public @interface Nullable {
}
