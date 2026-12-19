package cn.interviewlab;

import java.time.OffsetDateTime;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.IdType;

@TableName("interviews")
public class Interview {
    @TableId(type = IdType.INPUT)
    public String id;
    public String owner;
    public String role;
    public String difficulty;
    public String resumeId;
    public String knowledgeTopic;
    public int questionLimit;
    public int revision;
    public String turns;
    public String report;
    public OffsetDateTime createdAt;
}
