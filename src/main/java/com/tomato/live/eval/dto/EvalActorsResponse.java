package com.tomato.live.eval.dto;

import java.util.List;

public record EvalActorsResponse(List<EvalRiderDto> riders, List<EvalActorDto> restaurants, List<EvalActorDto> customers)
{

}