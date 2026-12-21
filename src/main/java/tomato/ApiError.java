package tomato;

public final class ApiError extends RuntimeException {
    public final int status;
    public final String code;
    public ApiError(int status,String code,String message){super(message);this.status=status;this.code=code;}
    public static ApiError bad(String message){return new ApiError(422,"VALIDATION_ERROR",message);}
    public static ApiError conflict(String code,String message){return new ApiError(409,code,message);}
    public static ApiError deny(){return new ApiError(403,"FORBIDDEN","You cannot perform this action.");}
    public static ApiError missing(String what){return new ApiError(404,"NOT_FOUND",what+" not found.");}
}
