import http from 'node:http';
function tokens(value) {
  return Array.from(value.normalize('NFKC').toLowerCase().matchAll(/[a-z0-9]+(?:[_.-][a-z0-9]+)*|[㐀-䶿一-鿿]+/gu), m => m[0])
    .flatMap(word => /^[a-z0-9]/.test(word) ? [word.replace(/[_.-]/g,'')] :
      word.length === 1 ? [word] : Array.from({length:word.length-1},(_,i)=>word.slice(i,i+2)));
}
function embed(value) {
  const vector = new Array(192).fill(0);
  for (const token of tokens(value)) {
    let hash = 1;
    for (const c of token) hash = (Math.imul(hash,31) + c.charCodeAt(0)) >>> 0;
    vector[hash % vector.length] += /^[a-z0-9]/.test(token) ? 2 : 1;
  }
  vector[0] += 0.001;
  return vector;
}
http.createServer(async (req,res) => {
  let raw='';
  for await (const chunk of req) raw+=chunk;
  const body=JSON.parse(raw);
  res.setHeader('Content-Type','application/json');
  if(req.url==='/v1/embeddings') {
    const data=(Array.isArray(body.input)?body.input:[body.input]).map((v,index)=>({object:'embedding',index,embedding:embed(v)}));
    return res.end(JSON.stringify({object:'list',data,model:body.model,usage:{prompt_tokens:1,total_tokens:1}}));
  }
  if(req.url==='/rerank'){
    const seen=[...new Set(tokens(body.query))];
    const results=body.documents.map((doc,index)=>{
      const set=new Set(tokens(doc));
      return {index,relevance_score:seen.reduce((sum,term)=>sum+(set.has(term)?(/^[a-z0-9]/.test(term)?3:1):0),0)};
    });
    return res.end(JSON.stringify({results}));
  }
  res.statusCode=404;
  res.end('{}');
}).listen(18191,'127.0.0.1');
