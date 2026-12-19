package cn.interviewlab;

import java.time.OffsetDateTime;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.IdType;

@TableName("resumes")
public class Resume {
    @TableId(type = IdType.INPUT)
    public String id;
    public String owner;
    public String filename;
    public String content;
    public String analysis;
    public String aiAnalysis;
    public OffsetDateTime createdAt;
}
